package app.leafdam

import android.accessibilityservice.AccessibilityService
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

/** 오늘 through the real activity and Room file: the summary, the sheet, what is coming, and nothing left to do. */
class TodayScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        wipe()
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun wipe() {
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Stores a plant to be watered every 3 days, next on [due]; without a schedule when it is null. */
    private fun store(name: String, due: Long?) = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val id = PlantRepository(database).add(name, null).id
        if (due != null) WateringScheduleRepository(database).save(WateringSchedule(id, 3, due))
    }

    private fun storeCare(plantId: Long, type: CareType, due: Long) = runBlocking {
        CareRepository(LeafdamEnvironment.database(context)).saveSchedule(CareSchedule(plantId, type, 30, due))
    }

    private fun recorded(kind: String) = countRows(context, "SELECT COUNT(*) FROM watering_events WHERE kind = '$kind'")

    private fun assertSummary(text: String, count: String) = assertEquals(listOf(text, "오늘 돌볼 식물", count), compose.textsOf("today-summary"))

    @Test
    fun theSummaryCountsPlantsAndTheDayEndsWithWhatIsComing() {
        store("몬스테라", TODAY)
        store("스투키", TODAY)
        store("고무나무", TODAY + 3)
        storeCare(1, CareType.FERTILIZING, TODAY - 2)
        storeCare(3, CareType.REPOTTING, TODAY + 30)
        launch()
        compose.node("today-date").assertTextEquals("1월 12일 (화)")
        assertSummary("지금 할 수 있는 돌봄", "2개") // three tasks, two plants
        compose.node("today-care-fertilizing-1").assertTextContains("비료 1월 10일 예정").assertTextContains("2일 지남")

        compose.tap("done-2")
        compose.awaitText("snackbar", "스투키에 물을 줬어요. 다음 물주기는 1월 15일이에요.")
        compose.awaitText("today-summary", "1개")
        assertSummary("아직 할 일이 있어요", "1개")
        compose.tap("done-1")
        compose.tap("care-done-fertilizing-1")
        compose.node("today-empty").assertTextEquals("오늘 돌봄을 마쳤어요")
        compose.awaitGone("today-summary")

        // The next seven days, the closest first; the repotting in 30 days is not among them.
        compose.node("upcoming-watering-1").assertTextEquals("몬스테라 물주기", "1월 15일 (금) · 3일 뒤")
        compose.node("upcoming-watering-3").assertTextEquals("고무나무 물주기", "1월 15일 (금) · 3일 뒤")
        assertFalse(compose.isShown("upcoming-repotting-3"))
        compose.tap("upcoming-watering-3")
        compose.awaitText("detail-name", "고무나무")
        compose.tap("back")
        compose.node("upcoming-watering-3").assertIsDisplayed()

        compose.tap("show-plants")
        compose.awaitTag("plant-item-1")
    }

    @Test
    fun undoBringsTheCardAndTheCountBack() {
        store("몬스테라", TODAY)
        launch()
        compose.tap("done-1")
        compose.awaitText("today-empty", "오늘 돌봄을 마쳤어요")
        compose.tap("snackbar-action")
        compose.node("today-item-1").assertTextContains("오늘 물주기")
        assertSummary("지금 할 수 있는 돌봄", "1개") // a record that was taken back does not count
        compose.awaitGone("today-empty")
    }

    @Test
    fun theSheetSaysWhereEachChoiceLeadsAndLeavingItRecordsNothing() {
        store("몬스테라", TODAY - 1)
        launch()
        compose.tap("more-1")
        compose.node("snooze-1").assertTextEquals("내일로 미루기", "다음 물주기는 1월 13일이에요.")
        compose.node("skip-1").assertTextEquals("이번 회차 건너뛰기", "원래 간격을 이어 가요. 다음 물주기는 1월 14일이에요.")
        scenario!!.recreate()
        compose.awaitTag("snooze-1")
        compose.waitForIdle()
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        compose.awaitGone("watering-more")
        compose.tap("more-1")
        compose.tap("watering-more-keep")
        compose.awaitGone("watering-more")
        assertEquals(0, recorded("snoozed") + recorded("skipped"))

        compose.insteadOfWatering(1, "skip")
        compose.awaitText("snackbar", "몬스테라의 물주기를 건너뛰었어요. 다음 물주기는 1월 14일이에요.")
        compose.awaitTag("today-empty")
        assertEquals(1, recorded("skipped"))
    }

    @Test
    fun aSaveThatFailedIsSaidOnItsCardUntilTheNextTry() {
        store("몬스테라", TODAY)
        store("스투키", TODAY)
        launch()
        compose.awaitTag("done-2")
        whileWritesFail("watering_events") {
            compose.tap("done-2")
            compose.awaitText("today-item-2-failed", MESSAGE_SAVE_FAILED)
        }
        assertFalse(compose.isShown("today-item-1-failed"))
        compose.tap("done-2")
        compose.awaitGone("today-item-2")
        assertFalse(compose.isShown("today-item-2-failed"))
        assertEquals(1, recorded("completed"))
    }

    @Test
    fun withoutPlantsOrSchedulesItSaysWhatToDoNext() {
        launch()
        compose.node("today-empty").assertTextEquals("식물과 함께\n하루를 시작해요")
        compose.tap("add-first-plant")
        compose.type("plant-name", "몬스테라")
        for (step in 2..4) compose.goToStep(step)
        compose.tap("save-without-schedule")
        compose.awaitTag("detail-name")
        compose.openTab(Tab.TODAY)
        compose.awaitText("today-empty", "아직 돌봄 일정이 없어요")
        compose.setWatering(1, 7, TODAY + 1)
        compose.openTab(Tab.TODAY)
        compose.awaitText("today-empty", "오늘 할 일이 없어요")
        compose.node("upcoming-watering-1").assertTextEquals("몬스테라 물주기", "1월 13일 (수) · 내일")
    }

    @Test
    fun aScheduleMoreThanAWeekAwayIsNeitherListedNorTakenForNone() {
        store("몬스테라", TODAY + 8)
        launch()
        compose.awaitText("today-empty", "오늘 할 일이 없어요")
        compose.awaitText("today-empty-text", "앞으로 일주일은 돌볼 일이 없어요.")
        assertFalse(compose.isShown("upcoming-watering-1"))

        storeCare(1, CareType.FERTILIZING, TODAY) // every 30 days
        scenario!!.recreate()
        compose.tap("care-done-fertilizing-1")
        compose.awaitText("today-empty", "오늘 돌봄을 마쳤어요")
        compose.awaitText("today-empty-text", "앞으로 일주일은 돌볼 일이 없어요.")
        assertFalse(compose.isShown("upcoming-fertilizing-1"))

        store("스투키", TODAY + 7)
        scenario!!.recreate()
        compose.node("upcoming-watering-2").assertTextEquals("스투키 물주기", "1월 19일 (화) · 7일 뒤")
        compose.awaitText("today-empty-text", "다음 일정은 아래에서 확인해요.")
        assertFalse(compose.isShown("upcoming-watering-1"))
    }

    @Test
    fun largeTextOnANarrowPhoneTakesNoButtonAway() = onSmallScreen {
        store("아침 햇살이 드는 큰 창가의 몬스테라 델리시오사", TODAY)
        ActivityScenario.launch(MainActivity::class.java).use {
            for (tag in listOf("more-1", "done-1")) {
                compose.node(tag)
                compose.awaitWhole(tag)
            }
            compose.tap("more-1")
            for (tag in listOf("snooze-1", "skip-1", "watering-more-keep")) {
                compose.node(tag)
                compose.awaitWhole(tag)
            }
            compose.tap("snooze-1")
            compose.onNodeWithTag("today-empty").assertExists()
        }
    }
}
