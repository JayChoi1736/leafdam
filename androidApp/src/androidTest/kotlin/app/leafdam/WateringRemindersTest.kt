package app.leafdam

import android.app.NotificationManager
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.AccountPartitions
import app.leafdam.data.CloseResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.schedule.Occurrence
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Reminders on the emulator with the real AlarmManager, NotificationManager and Room file. "Now" and the
 * zone come from LeafdamEnvironment.clock (synthetic 2027 dates), so a reminder "fires" when the test
 * moves the clock and runs the same sync the alarm receiver runs. Every reminder shown is counted and then
 * cleared, so a second display of the same occurrence adds to the count even though it reuses the id.
 * Cases: docs/notification-acceptance-scenarios.md NT-02a, NT-03a/b, NT-04a/c and docs/notifications.md.
 */
class WateringRemindersTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val now = AtomicLong(ms("2027-01-11T11:00:00Z")) // Seoul 01-11 20:00
    private val zone = AtomicReference(seoul)
    private var shownCount = 0
    private var savedZone: String? = null

    private companion object {
        val seoul = TimeZone.of("Asia/Seoul")
        val losAngeles = TimeZone.of("America/Los_Angeles")
        fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()
        fun day(iso: String) = LocalDate.parse(iso).toEpochDays()
    }

    private fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }.trim()
    }

    /** Clears alarms, notified records and notifications left by any earlier test. */
    private fun resetReminders() {
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        sync() // empty database: cancels every alarm the last sync recorded
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        notifications.cancelAll()
    }

    @Before
    fun setUp() {
        allowNotifications()
        LeafdamEnvironment.clock = AppClock({ now.get() }, { zone.get() })
        resetReminders()
        assertTrue("notifications must be allowed for these cases", WateringReminders.canPost(context))
    }

    @After
    fun tearDown() {
        savedZone?.let { shell("cmd alarm set-timezone $it") }
        resetReminders()
        LeafdamEnvironment.clock = AppClock.System
    }

    private val database get() = LeafdamEnvironment.database(context)

    private fun sync() = runBlocking { WateringReminders.sync(context) }

    private fun seed(interval: Int, due: String): Long = runBlocking {
        val plant = PlantRepository(database).add("몬스테라")
        WateringScheduleRepository(database).save(WateringSchedule(plant.id, interval, day(due)))
        plant.id
    }

    /** Moves the clock and runs what the alarm receiver runs. */
    private fun at(iso: String) {
        now.set(ms(iso))
        val before = WateringReminders.notified(context)
        sync()
        awaitShownIds((WateringReminders.notified(context) - before).map { it.plantId.hashCode() }.sorted())
        countShown()
    }

    private fun countShown() {
        val ours = notifications.activeNotifications.filter { it.notification.channelId == WateringReminders.CHANNEL_ID }
        shownCount += ours.size
        notifications.cancelAll()
        // cancelAll is handled later on the notification service's thread; until then the same notification
        // would be counted again by the next call.
        awaitShownIds(emptyList())
    }

    /** Ids of the reminders on screen now. */
    private fun shownIds(): List<Int> =
        notifications.activeNotifications.filter { it.notification.channelId == WateringReminders.CHANNEL_ID }.map { it.id }.sorted()

    /** Waits up to 5 s for the shown reminders to be [expected]: posting and canceling are both handled asynchronously. */
    private fun awaitShownIds(expected: List<Int>) {
        val deadline = System.currentTimeMillis() + 5_000
        while (shownIds() != expected && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(expected, shownIds())
    }

    private fun alarmOf(plantId: Long): Pair<Long, Long>? = WateringReminders.pendingAlarms(context)[plantId]

    @Test
    fun repeatedSyncsKeepOneAlarmAndShowTheOccurrenceOnceAt0900() {
        val p1 = seed(3, "2027-01-12")
        repeat(3) { sync() } // NT-02c: toggling and reopening never stacks alarms
        assertEquals(day("2027-01-12") to ms("2027-01-12T00:00:00Z"), alarmOf(p1))
        assertEquals(1, WateringReminders.pendingAlarms(context).size)
        assertTrue(WateringReminders.hasAlarm(context, p1))

        at("2027-01-11T23:59:00Z") // Seoul 08:59, not yet
        assertEquals(0, shownCount)
        at("2027-01-12T00:00:00Z") // 09:00
        assertEquals(1, shownCount)
        assertFalse(WateringReminders.hasAlarm(context, p1))
        assertEquals(setOf(Occurrence(p1, day("2027-01-12"))), WateringReminders.notified(context))
        at("2027-01-12T00:30:00Z")
        at("2027-01-12T14:59:00Z") // 23:59, still open
        at("2027-01-13T00:00:00Z") // next day 09:00: no reminder for the overdue occurrence (NP-8)
        assertEquals(1, shownCount)
        assertEquals(null, alarmOf(p1))
    }

    @Test
    fun processRestartAfterRebootReschedulesWithoutDuplicates() {
        val p1 = seed(3, "2027-01-12")
        sync()
        // NT-03a: power off loses alarms; BOOT_COMPLETED starts a new process that runs sync.
        LeafdamEnvironment.closeDatabase()
        at("2027-01-11T11:05:00Z")
        assertEquals(day("2027-01-12") to ms("2027-01-12T00:00:00Z"), alarmOf(p1))
        assertTrue(WateringReminders.hasAlarm(context, p1))
        at("2027-01-12T00:00:00Z")
        LeafdamEnvironment.closeDatabase()
        at("2027-01-12T00:10:00Z") // a reboot after the reminder does not repeat it
        assertEquals(1, shownCount)
    }

    @Test
    fun offAt0900ShowsOnceLateTheSameDayOnly() {
        val p1 = seed(3, "2027-01-12")
        at("2027-01-11T23:50:00Z") // 08:50, then powered off past 09:00
        assertEquals(0, shownCount)
        at("2027-01-12T00:20:00Z") // NT-03b: on at 09:20 -> shown now (NP-3)
        assertEquals(1, shownCount)
        at("2027-01-12T00:25:00Z")
        assertEquals(1, shownCount)

        val p2 = seed(2, "2027-01-12")
        at("2027-01-12T15:10:00Z") // off until Seoul 01-13 00:10: the missed day is not caught up
        assertEquals(1, shownCount)
        assertEquals(null, alarmOf(p2))
    }

    @Test
    fun zoneChangeBroadcastReschedulesWithoutOpeningTheApp() {
        val p1 = seed(3, "2027-01-12")
        sync()
        assertEquals(ms("2027-01-12T00:00:00Z"), alarmOf(p1)!!.second)
        // NT-04a: the system zone change reaches ReminderRescheduleReceiver; no activity is running.
        savedZone = shell("getprop persist.sys.timezone").ifBlank { "GMT" }
        zone.set(losAngeles)
        shell("cmd alarm set-timezone America/Los_Angeles")
        val deadline = System.currentTimeMillis() + 10_000
        while (alarmOf(p1)?.second != ms("2027-01-12T17:00:00Z") && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertEquals(day("2027-01-12") to ms("2027-01-12T17:00:00Z"), alarmOf(p1)) // LA 01-12 09:00
        at("2027-01-12T00:00:00Z") // the old Seoul instant, LA 01-11 16:00: nothing
        assertEquals(0, shownCount)
        at("2027-01-12T17:00:00Z")
        at("2027-01-13T07:59:00Z")
        assertEquals(1, shownCount)
    }

    @Test
    fun shownInSeoulThenMovingWestDoesNotRepeat() {
        val p1 = seed(3, "2027-01-12")
        sync()
        at("2027-01-12T00:00:00Z")
        assertEquals(1, shownCount)
        zone.set(losAngeles) // NT-04c: LA 01-11 17:00, the same local morning comes again
        at("2027-01-12T01:00:00Z")
        assertEquals(null, alarmOf(p1))
        at("2027-01-12T17:00:00Z") // LA 01-12 09:00
        assertEquals(1, shownCount)
    }

    @Test
    fun eastwardPastTheTimeShowsOnceLate() {
        zone.set(losAngeles)
        now.set(ms("2027-01-12T04:00:00Z")) // LA 01-11 20:00
        val p1 = seed(3, "2027-01-12")
        sync()
        assertEquals(ms("2027-01-12T17:00:00Z"), alarmOf(p1)!!.second)
        zone.set(seoul) // NT-04b: Seoul 01-12 13:00
        at("2027-01-12T04:00:00Z")
        at("2027-01-12T17:00:00Z") // the old LA instant
        assertEquals(1, shownCount)
    }

    @Test
    fun closingTheOccurrenceMovesTheAlarmAndTheClosedOneIsNotShown() = runBlocking {
        val p1 = seed(3, "2027-01-12")
        now.set(ms("2027-01-11T23:00:00Z")) // Seoul 01-12 08:00, due today, before 09:00
        sync()
        assertEquals(ms("2027-01-12T00:00:00Z"), alarmOf(p1)!!.second)
        val closed = WateringRepository(database)
            .close(p1, day("2027-01-12"), WateringEventKind.COMPLETED, "e1", now.get(), seoul)
        assertEquals(day("2027-01-15"), (closed as CloseResult.Closed).nextDueEpochDay)
        sync()
        assertEquals(day("2027-01-15") to ms("2027-01-15T00:00:00Z"), alarmOf(p1)) // exactly one alarm, for the new occurrence
        at("2027-01-12T00:00:00Z")
        at("2027-01-12T05:00:00Z")
        assertEquals(0, shownCount)
        at("2027-01-15T00:00:00Z")
        assertEquals(1, shownCount)
    }

    /** ACC-03, ACC-05: after a switch the last account's alarms are gone and its shown reminder is taken back. */
    @Test
    fun anotherAccountsRemindersAreCanceledAndComeBackWithoutRepeating() {
        val partitions = AccountPartitions(database)
        runBlocking { partitions.signedIn("user-a") }
        val dueToday = seed(3, "2027-01-12")
        val dueLater = seed(7, "2027-01-14")
        now.set(ms("2027-01-12T00:00:00Z")) // Seoul 09:00
        sync()
        awaitShownIds(listOf(dueToday.hashCode()))
        assertTrue(WateringReminders.hasAlarm(context, dueLater))

        runBlocking { partitions.signedIn("user-b") }
        sync()
        awaitShownIds(emptyList())
        assertFalse(WateringReminders.hasAlarm(context, dueLater))
        assertEquals(emptyMap<Long, Pair<Long, Long>>(), WateringReminders.pendingAlarms(context))

        // Back on A the alarm returns, and the reminder already shown today is not shown again (NP-8).
        runBlocking { partitions.signedIn("user-a") }
        sync()
        assertTrue(WateringReminders.hasAlarm(context, dueLater))
        Thread.sleep(500) // a repeated post would be on screen by now
        assertEquals(emptyList<Int>(), shownIds())
    }

    /**
     * ACC-05: A's reminder, left in the tray and recomputed on A [daysLater] days after it was shown, is taken
     * back once [switch] makes another partition active. The record that stops a repeat is kept only two days
     * past the due day, so from the third day only the tray still knows the reminder is there.
     */
    private fun reminderLeftInTheTrayIsTakenBack(daysLater: Int, switch: suspend AccountPartitions.() -> Unit) {
        val partitions = AccountPartitions(database)
        runBlocking { partitions.signedIn("user-a") }
        val p1 = seed(3, "2027-01-12")
        now.set(ms("2027-01-12T00:00:00Z")) // Seoul 09:00
        sync()
        awaitShownIds(listOf(p1.hashCode()))

        now.set(ms("2027-01-12T00:00:00Z") + daysLater * 86_400_000L)
        sync()
        awaitShownIds(listOf(p1.hashCode())) // still on A, not dismissed, not shown again
        assertEquals(daysLater <= 2, Occurrence(p1, day("2027-01-12")) in WateringReminders.notified(context))

        runBlocking { partitions.switch() }
        sync()
        awaitShownIds(emptyList())
    }

    @Test
    fun aReminderShownTodayIsTakenBackOnSignOut() =
        reminderLeftInTheTrayIsTakenBack(0) { show(Partition.Guest) }

    @Test
    fun aReminderShownThreeDaysAgoIsTakenBackOnSignOut() =
        reminderLeftInTheTrayIsTakenBack(3) { show(Partition.Guest) }

    @Test
    fun aReminderShownThreeDaysAgoIsTakenBackForAnotherAccount() =
        reminderLeftInTheTrayIsTakenBack(3) { signedIn("user-b") }
}
