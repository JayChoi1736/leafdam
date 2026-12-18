package app.leafdam.schedule

import app.leafdam.data.WateringSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

// Cases follow docs/notification-acceptance-scenarios.md (NT-xx) with the decisions in
// docs/notifications.md: 09:00 local (NP-2), late once within the due date (NP-3), local time kept
// across zones with DST gaps moved forward and overlaps on the first occurrence (NP-4), one reminder per
// occurrence and none on later days (NP-8). Times are synthetic; nothing here touches a device.
class ReminderRulesTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")
    private val newYork = TimeZone.of("America/New_York")

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun utc(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()
    private val p1 = WateringSchedule(1, 3, day("2027-01-12"))

    /**
     * The device side of reminders, as the Android code does it: one alarm per plant, recomputed by
     * [sync] on app start, alarm, boot and zone change; the alarm shows the reminder when the rule says now.
     */
    private class Device(var zone: TimeZone, var now: Long, var schedule: WateringSchedule, var allowed: Boolean = true) {
        val notified = mutableSetOf<Occurrence>()
        val shown = mutableListOf<Long>()
        var alarm: Long? = null

        fun sync() {
            val at = reminderTrigger(schedule, now, zone, notified)
            alarm = when {
                at == null -> null
                at > now -> at
                allowed -> { shown += now; notified += schedule.openOccurrence; null }
                else -> null
            }
        }

        fun advanceTo(t: Long) {
            while (alarm != null && alarm!! <= t) {
                now = alarm!!
                sync()
            }
            now = t
        }

        fun changeZone(newZone: TimeZone) { zone = newZone; sync() }

        /** Alarms do not survive a power cycle; BOOT_COMPLETED runs [sync] at [bootedAt]. */
        fun reboot(bootedAt: Long) { alarm = null; now = bootedAt; sync() }
    }

    @Test
    fun reminderIsAt0900LocalOnTheDueDate() {
        assertEquals(utc("2027-01-12T00:00:00Z"), reminderInstant(day("2027-01-12"), seoul))
        assertEquals(utc("2027-01-12T17:00:00Z"), reminderInstant(day("2027-01-12"), losAngeles))
        assertEquals(utc("2027-01-12T00:00:00Z"), reminderTrigger(p1, utc("2027-01-11T11:00:00Z"), seoul, emptySet()))
    }

    @Test
    fun overdueAndAlreadyShownGetNoReminder() {
        // Seoul 01-13 10:00: due 01-12 is overdue. NP-3/NP-8: no next-day reminder.
        assertNull(reminderTrigger(p1, utc("2027-01-13T01:00:00Z"), seoul, emptySet()))
        assertNull(reminderTrigger(p1, utc("2027-01-11T11:00:00Z"), seoul, setOf(Occurrence(1, day("2027-01-12")))))
        // Another plant's or another date's record does not hide this occurrence.
        assertEquals(
            utc("2027-01-12T00:00:00Z"),
            reminderTrigger(p1, utc("2027-01-11T11:00:00Z"), seoul, setOf(Occurrence(2, day("2027-01-12")), Occurrence(1, day("2027-01-09")))),
        )
    }

    @Test
    fun dueTodayAfter0900IsShownNowUntilMidnight() {
        val tenAm = utc("2027-01-12T01:00:00Z")
        assertEquals(tenAm, reminderTrigger(p1, tenAm, seoul, emptySet()))
        val lastMilli = utc("2027-01-12T14:59:59.999Z") // Seoul 23:59:59.999
        assertEquals(lastMilli, reminderTrigger(p1, lastMilli, seoul, emptySet()))
        assertNull(reminderTrigger(p1, utc("2027-01-12T15:00:00Z"), seoul, emptySet()))
    }

    @Test
    fun nt01aDeniedShowsNothingAndNt02bAllowingLateShowsOnceThatDay() {
        val d = Device(seoul, utc("2027-01-10T03:00:00Z"), p1, allowed = false)
        d.sync()
        d.advanceTo(utc("2027-01-12T00:30:00Z")) // Seoul 09:30
        assertEquals(emptyList(), d.shown)
        d.allowed = true
        d.advanceTo(utc("2027-01-12T01:00:00Z"))
        d.sync() // app opened after allowing, Seoul 10:00
        d.sync()
        d.advanceTo(utc("2027-01-13T14:59:00Z"))
        assertEquals(listOf(utc("2027-01-12T01:00:00Z")), d.shown)
    }

    @Test
    fun nt02aAllowedBeforeDueShowsOnceAt0900() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1, allowed = false)
        d.sync()
        d.allowed = true
        repeat(3) { d.sync() } // NT-02c: toggling and opening the app does not stack alarms
        d.advanceTo(utc("2027-01-12T14:59:00Z"))
        assertEquals(listOf(utc("2027-01-12T00:00:00Z")), d.shown)
    }

    @Test
    fun allowedThenDeniedShowsNothingAndDoesNotCatchUpTheNextDay() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1)
        d.sync()
        d.allowed = false
        d.advanceTo(utc("2027-01-12T00:30:00Z"))
        assertEquals(emptyList(), d.shown)
        d.allowed = true
        d.advanceTo(utc("2027-01-12T15:30:00Z")) // Seoul 01-13 00:30
        d.sync()
        assertEquals(emptyList(), d.shown)
    }

    @Test
    fun nt03aRebootBeforeDueShowsOnceAt0900() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1)
        d.sync()
        d.reboot(utc("2027-01-11T11:05:00Z"))
        assertEquals(utc("2027-01-12T00:00:00Z"), d.alarm)
        d.advanceTo(utc("2027-01-12T00:30:00Z"))
        d.reboot(utc("2027-01-12T00:40:00Z")) // a second reboot after the reminder does not repeat it
        d.advanceTo(utc("2027-01-12T14:59:00Z"))
        assertEquals(listOf(utc("2027-01-12T00:00:00Z")), d.shown)
    }

    @Test
    fun nt03bOffAt0900ShowsOnceAfterBootAndNotOnLaterDays() {
        val d = Device(seoul, utc("2027-01-11T23:50:00Z"), p1)
        d.sync()
        d.alarm = null // powered off at 08:50, alarm lost
        d.reboot(utc("2027-01-12T00:20:00Z")) // on at 09:20
        d.advanceTo(utc("2027-01-14T00:00:00Z"))
        d.sync()
        assertEquals(listOf(utc("2027-01-12T00:20:00Z")), d.shown)

        val nextDay = Device(seoul, utc("2027-01-11T23:50:00Z"), p1)
        nextDay.reboot(utc("2027-01-12T15:10:00Z")) // off until Seoul 01-13 00:10
        assertEquals(emptyList(), nextDay.shown)
    }

    @Test
    fun nt03cClosedOccurrenceIsNotRemindedAfterReboot() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1)
        d.sync()
        d.schedule = p1.copy(nextDueEpochDay = day("2027-01-14")) // completed on 01-11 (WD-3)
        d.sync()
        d.reboot(utc("2027-01-11T11:10:00Z"))
        assertEquals(utc("2027-01-14T00:00:00Z"), d.alarm)
        d.advanceTo(utc("2027-01-14T14:59:00Z"))
        assertEquals(listOf(utc("2027-01-14T00:00:00Z")), d.shown)
    }

    @Test
    fun nt04aSeoulToLosAngelesKeepsLocal0900Once() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1)
        d.sync()
        d.changeZone(losAngeles)
        assertEquals(utc("2027-01-12T17:00:00Z"), d.alarm) // LA 01-12 09:00, the old Seoul instant is gone
        d.advanceTo(utc("2027-01-13T07:59:00Z"))
        assertEquals(listOf(utc("2027-01-12T17:00:00Z")), d.shown)
    }

    @Test
    fun nt04bLosAngelesToSeoulAfter0900ShowsOnceLate() {
        val d = Device(losAngeles, utc("2027-01-12T04:00:00Z"), p1)
        d.sync()
        assertEquals(utc("2027-01-12T17:00:00Z"), d.alarm)
        d.changeZone(seoul) // Seoul 01-12 13:00, 09:00 already passed
        d.advanceTo(utc("2027-01-13T18:00:00Z"))
        assertEquals(listOf(utc("2027-01-12T04:00:00Z")), d.shown)
    }

    @Test
    fun nt04cShownInSeoulThenMovingWestDoesNotRepeat() {
        val d = Device(seoul, utc("2027-01-11T11:00:00Z"), p1)
        d.sync()
        d.advanceTo(utc("2027-01-12T01:00:00Z"))
        d.changeZone(losAngeles) // LA 01-11 17:00
        assertNull(d.alarm)
        d.advanceTo(utc("2027-01-13T07:59:00Z"))
        assertEquals(listOf(utc("2027-01-12T00:00:00Z")), d.shown)
    }

    @Test
    fun nt04d1DstGapMovesForwardByTheGap() {
        val due = day("2027-03-14")
        // 02:30 does not exist; 02:30 + 1h gap = 03:30 EDT = 07:30 UTC.
        assertEquals(utc("2027-03-14T07:30:00Z"), reminderInstant(due, newYork, kotlinx.datetime.LocalTime(2, 30)))
        // The product time 09:00 is outside the gap and stays 09:00 EDT.
        assertEquals(utc("2027-03-14T13:00:00Z"), reminderInstant(due, newYork))
        val d = Device(newYork, utc("2027-03-14T03:00:00Z"), WateringSchedule(1, 3, due)) // 03-13 22:00 EST
        d.sync()
        d.advanceTo(utc("2027-03-15T03:59:00Z"))
        assertEquals(listOf(utc("2027-03-14T13:00:00Z")), d.shown)
    }

    @Test
    fun nt04d2DstOverlapUsesTheFirstOccurrenceOnce() {
        val due = day("2027-11-07")
        // 01:30 happens at 05:30 UTC (EDT) and 06:30 UTC (EST); the first one is used.
        assertEquals(utc("2027-11-07T05:30:00Z"), reminderInstant(due, newYork, kotlinx.datetime.LocalTime(1, 30)))
        assertEquals(utc("2027-11-07T14:00:00Z"), reminderInstant(due, newYork)) // 09:00 EST
        val d = Device(newYork, utc("2027-11-07T02:00:00Z"), WateringSchedule(1, 3, due)) // 11-06 22:00 EDT
        d.sync()
        d.advanceTo(utc("2027-11-07T06:00:00Z"))
        d.sync() // a resync inside the repeated hour
        d.advanceTo(utc("2027-11-08T04:59:00Z"))
        assertEquals(listOf(utc("2027-11-07T14:00:00Z")), d.shown)
    }
}
