package app.leafdam

import android.app.NotificationManager
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The core flow on the device's own clock, photo picker, permission dialog and alarm service, for every
 * Android version the app supports (docs/compatibility.md). scripts/compat_matrix.py runs the two tests
 * with `freshInstall=true`, each in a process of its own: the first on an app installed a moment ago, the
 * second after the app was stopped. Any other run keeps to the first one and removes its records.
 */
class CoreFlowTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val freshInstall = InstrumentationRegistry.getArguments().getString("freshInstall") == "true"
    private val photoFolder = File(context.filesDir, "growth-photos")
    private val today: LocalDate = LocalDate.now()
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun noRecordsUnlessTheScriptKeptThem() {
        if (!freshInstall) wipe()
    }

    @After
    fun close() {
        scenario?.close()
        if (!freshInstall) wipe()
    }

    private fun wipe() {
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        runBlocking { WateringReminders.sync(context) } // empty store: cancels the alarms of this test
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        photoFolder.deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.awaitTag("today-empty")
    }

    /** The app has no nodes to look at while a system screen covers it. */
    private fun awaitAppInFront() {
        val deadline = System.currentTimeMillis() + 20_000
        while (scenario!!.state != Lifecycle.State.RESUMED && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
    }

    /** When the alarm service itself will wake the app, whatever the app remembers about it. */
    private fun systemAlarms(): Set<Long> =
        Regex("""Alarm\{\S+ type 0 (?:when|origWhen) (\d+) .*\bapp\.leafdam\}""").findAll(runInShell("dumpsys alarm"))
            .map { it.groupValues[1].toLong() }.toSet()

    private fun assertReminderSetFor(day: LocalDate) {
        val nine = day.atTime(LocalTime.of(9, 0)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        compose.waitUntil("the alarm for $day 09:00", 20_000) { systemAlarms() == setOf(nine) }
    }

    @Test
    fun aPlantAWateringAndAPhotoAreRecordedAndTheNextReminderIsSet() {
        val photo = addPhotoToDevice(PHOTO_NAME)
        launch()
        compose.addPlant("몬스테라", "거실")

        compose.openPlant(1)
        compose.tap("edit-schedule")
        compose.pickInterval(3)
        compose.pickDay("schedule-next-day", today.toEpochDay())
        val asks = WateringReminders.shouldAskPermission(context)
        if (freshInstall) assertEquals("Android 13 and later ask on a fresh install", Build.VERSION.SDK_INT >= 33, asks)
        compose.tap("save")
        compose.waitUntil("the schedule form closing", 20_000) {
            compose.onAllNodesWithTag("schedule").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        if (asks) answerPermissionDialog("permission_allow_button")
        awaitAppInFront()
        compose.awaitText("detail-next-due", "오늘 물주기")
        assertTrue("reminders can be shown", WateringReminders.canPost(context))

        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitGone("today-item-1")
        assertReminderSetFor(today.plusDays(3))

        compose.openPlant(1)
        compose.tap("add-growth")
        compose.type("growth-memo", "새 잎 2장")
        compose.tap("pick-photo")
        compose.tap("photo-gallery")
        pickInSystemPicker(PHOTO_NAME) { scenario!!.state == Lifecycle.State.RESUMED }
        compose.awaitTag("remove-photo") // offered once a photo is attached
        compose.tap("save")
        compose.awaitTag("growth-photo-0")
        assertArrayEquals("the app's copy of the photo", photo, photoFolder.listFiles()!!.single().readBytes())
    }

    @Test
    fun theRecordsAndTheReminderAreThereAfterTheAppWasStopped() {
        assumeTrue("only after the first test in a process before this one (scripts/compat_matrix.py)", freshInstall)
        launch()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1").assertTextContains("몬스테라").assertTextContains("거실")

        compose.openPlant(1)
        val next = today.plusDays(3)
        val year = if (next.year == today.year) "" else "${next.year}년 "
        compose.node("detail-next-due").assertTextEquals("다음 물주기 $year${next.monthValue}월 ${next.dayOfMonth}일 · 3일 뒤")
        compose.node("growth-0").assertTextContains("새 잎 2장")
        compose.node("growth-photo-0").assertIsDisplayed()
        compose.openHistory()
        compose.tap("history-kind-watering")
        compose.awaitText("history-0", "물 줌")
        assertReminderSetFor(next)
    }

    private companion object {
        const val PHOTO_NAME = "leafdam-core-flow.png"
    }
}
