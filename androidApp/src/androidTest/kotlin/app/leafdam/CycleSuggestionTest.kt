package app.leafdam

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Cycle suggestions through the real activity and Room file (docs/care-suggestions.md): the soil pick,
 * each suggestion with its reason, 거절 saving nothing, 승인 saving at once and surviving a restart,
 * an activity recreation, a schedule changed underneath, and the watering reminder following an
 * approved watering suggestion. Dates as in [CareScheduleTest]: 2027-01-12 08:00 in Seoul, winter.
 * The plant has watering every 7 days due today, fertilizing every 30 days due in 5, repotting every
 * 12 days due in 1.
 */
class CycleSuggestionTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = AtomicLong(ms("2027-01-11T23:00:00Z"))
    private val zone = AtomicReference(TimeZone.of("Asia/Seoul"))
    private var scenario: ActivityScenario<MainActivity>? = null

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()

    private fun day(iso: String) = LocalDate.parse(iso).toEpochDays()

    @Before
    fun freshInstall() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.clock = AppClock({ now.get() }, { zone.get() })
    }

    @After
    fun cleanUp() {
        scenario?.close()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeDatabase()
        launch()
    }

    /** Screens read Room on IO after they compose; every helper waits for [tag] first. */
    private fun waitForTag(tag: String) {
        compose.waitUntil("a node tagged '$tag'", 10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForGone(tag: String) {
        compose.waitUntil("no node tagged '$tag'", 10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    /** Waits until node [tag] shows [value], for changes a tap starts on IO. */
    private fun waitForText(tag: String, value: String) {
        compose.waitUntil("'$tag' showing '$value'", 10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(value) } == true
            }
        }
    }

    private fun tap(tag: String) {
        waitForTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        waitForTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun text(tag: String): SemanticsNodeInteraction {
        waitForTag(tag)
        return compose.onNodeWithTag(tag).performScrollTo()
    }

    private fun assertNoTag(tag: String) {
        assertEquals("no node tagged '$tag'", 0, compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    private fun setCare(type: String, interval: String, nextIn: String) {
        tap("edit-care-$type")
        type("schedule-interval", interval)
        type("schedule-next-in", nextIn)
        tap("save")
        waitForText("detail-care-$type", "${interval}일마다")
    }

    /** The plant 몬스테라 with its three schedules, open on its detail. */
    private fun plantWithThreeSchedules() {
        launch()
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "7")
        type("schedule-next-in", "0")
        tap("save")
        waitForText("detail-interval", "7일마다")
        setCare("fertilizing", "30", "5")
        setCare("repotting", "12", "1")
    }

    private fun assertWateringUnchanged() {
        text("detail-interval").assertTextEquals("주기: 7일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-12 (오늘)")
    }

    @Test
    fun aPlantWithoutSchedulesSaysSchedulesComeFirst() {
        launch()
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        tap("open-suggestions")
        text("suggestion-plant").assertTextEquals("몬스테라")
        text("suggestions-no-schedule").assertTextEquals("일정이 있어야 제안할 수 있어요. 식물 상세에서 물주기·비료·분갈이 일정을 먼저 설정해 주세요.")
        for (soil in listOf("dry", "moist", "wet", "compacted")) assertNoTag("soil-$soil")
        tap("back")
        text("detail-no-schedule").assertIsDisplayed()
    }

    @Test
    fun rejectingSavesNothingAndApprovingSavesAtOnceAndSurvivesARestart() {
        plantWithThreeSchedules()
        tap("open-suggestions")
        text("suggestion-plant").assertTextEquals("몬스테라")
        text("suggestion-intro").assertTextEquals("지금 흙 상태를 골라 주세요. 계절과 최근 완료 간격을 함께 보고 주기 변경을 제안해요. 승인하기 전에는 일정이 바뀌지 않아요.")
        text("soil-dry").assertTextEquals("말라 있음")
        text("soil-moist").assertTextEquals("촉촉함")
        text("soil-wet").assertTextEquals("축축함")
        text("soil-compacted").assertTextEquals("굳어서 물이 잘 안 빠짐")
        assertNoTag("suggestion-condition")
        tap("soil-wet")

        // Winter, wet soil on the due day: watering +1/3; winter fertilizing to 60 days; nothing for repotting.
        text("suggestion-condition").assertTextEquals("흙 상태: 축축함 · 계절: 겨울")
        text("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 2027-01-12 → 2027-01-15")
        text("suggestion-reason-watering")
            .assertTextEquals("물 줄 날이 됐는데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 더디게 말라 주기를 1/3만큼 늘려요.")
        text("suggestion-change-fertilizing").assertTextEquals("비료 주기 30일 → 60일 · 다음 비료 2027-01-17 → 2027-02-16")
        text("suggestion-reason-fertilizing").assertTextEquals(
            "겨울(12~2월)에는 식물이 거의 자라지 않아 비료를 덜 줘요. 주기가 60일보다 짧아 60일로 늘려요. 봄이 되면 비료 일정 수정에서 다시 줄일 수 있어요.",
        )
        text("suggestion-approve-watering").assertTextEquals("승인")
        text("suggestion-reject-watering").assertTextEquals("거절")
        text("suggestion-approve-fertilizing").assertTextEquals("승인")
        text("suggestion-reject-fertilizing").assertTextEquals("거절")
        assertNoTag("suggestion-change-repotting")
        assertNoTag("suggestions-none")

        // 거절: only that card goes, the schedule stays as it was, also after a restart.
        tap("suggestion-reject-watering")
        waitForText("suggestion-message", "제안을 거절했어요.")
        text("suggestion-message").assertTextEquals("제안을 거절했어요. 물주기 일정은 그대로예요.")
        waitForGone("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        text("suggestion-change-fertilizing").assertIsDisplayed()
        tap("back")
        assertWateringUnchanged()
        restart()
        tap("plant-item-1")
        assertWateringUnchanged()

        // Leaving the screen forgot the answer: the same suggestion comes again. 승인 of the fertilizing saves it.
        tap("open-suggestions")
        tap("soil-wet")
        text("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 2027-01-12 → 2027-01-15")
        tap("suggestion-approve-fertilizing")
        waitForText("suggestion-message", "비료 주기를 60일로")
        text("suggestion-message").assertTextEquals("비료 주기를 60일로 바꿨어요. 다음 비료 2027-02-16.")
        waitForGone("suggestion-change-fertilizing")
        text("suggestion-change-watering").assertIsDisplayed()
        tap("back")
        text("detail-care-fertilizing").assertTextEquals("비료: 60일마다 · 다음 2027-02-16 (35일 후)")
        assertWateringUnchanged()
        restart()
        tap("plant-item-1")
        text("detail-care-fertilizing").assertTextEquals("비료: 60일마다 · 다음 2027-02-16 (35일 후)")
        text("detail-care-repotting").assertTextEquals("분갈이: 12일마다 · 다음 2027-01-13 (내일)")

        // Compacted soil: only the repotting, which moves to today and is due in today's list.
        tap("open-suggestions")
        tap("soil-compacted")
        text("suggestion-condition").assertTextEquals("흙 상태: 굳어서 물이 잘 안 빠짐 · 계절: 겨울")
        text("suggestion-change-repotting").assertTextEquals("분갈이 주기 12일 → 9일 · 다음 분갈이 2027-01-13 → 2027-01-12")
        text("suggestion-reason-repotting")
            .assertTextEquals("흙이 굳어 물이 잘 빠지지 않으면 분갈이할 때가 가까워졌다는 신호예요. 주기를 1/4만큼 줄여 다음 분갈이를 앞당겨요.")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        tap("suggestion-approve-repotting")
        waitForText("suggestion-message", "분갈이 주기를 9일로")
        text("suggestion-message").assertTextEquals("분갈이 주기를 9일로 바꿨어요. 다음 분갈이 2027-01-12.")
        waitForGone("suggestion-change-repotting")
        assertNoTag("suggestions-none") // the message says what happened

        // Nothing is left to change for moist soil: the answered kind stays hidden and the others have no rule.
        tap("soil-moist")
        text("suggestions-none").assertTextEquals("지금 상태로는 바꿀 주기가 없어요.")
        tap("back")
        text("detail-care-repotting").assertTextEquals("분갈이: 9일마다 · 다음 2027-01-12 (오늘)")
        tap("back")
        text("today-care-repotting-1").assertTextContains("분갈이 오늘 · 2027-01-12 (오늘)")

        // Reopened with nothing answered, moist soil has no suggestion either.
        tap("plant-item-1")
        tap("open-suggestions")
        tap("soil-moist")
        text("suggestions-none").assertIsDisplayed()
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        assertNoTag("suggestion-change-repotting")
    }

    @Test
    fun anActivityRecreationKeepsTheSoilAndTheAnsweredKinds() {
        plantWithThreeSchedules()
        tap("open-suggestions")
        tap("soil-wet")
        tap("suggestion-reject-watering")
        waitForGone("suggestion-change-watering")

        scenario!!.recreate()

        text("suggestion-condition").assertTextEquals("흙 상태: 축축함 · 계절: 겨울")
        text("suggestion-change-fertilizing").assertTextEquals("비료 주기 30일 → 60일 · 다음 비료 2027-01-17 → 2027-02-16")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        assertNoTag("suggestions-none")

        // Leaving the screen forgets both.
        tap("back")
        tap("open-suggestions")
        assertNoTag("suggestion-condition")
        tap("soil-wet")
        text("suggestion-change-watering").assertIsDisplayed()
    }

    @Test
    fun aScheduleChangedUnderneathIsNotOverwrittenByTheSuggestion() {
        plantWithThreeSchedules()
        tap("open-suggestions")
        tap("soil-wet")
        text("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 2027-01-12 → 2027-01-15")

        // Another screen or device changes the watering schedule while the suggestion is on screen.
        runBlocking {
            WateringScheduleRepository(LeafdamEnvironment.database(context)).save(WateringSchedule(1, 5, day("2027-01-20")))
        }
        tap("suggestion-approve-watering")
        waitForText("suggestion-message", "그 사이 물주기 일정이 바뀌어")
        text("suggestion-message").assertTextEquals("그 사이 물주기 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요.")
        waitForGone("suggestion-change-watering")
        text("suggestion-change-fertilizing").assertIsDisplayed()
        tap("back")
        text("detail-interval").assertTextEquals("주기: 5일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-20 (8일 후)")
    }

    @Test
    fun approvingAWateringSuggestionMovesTheReminderAndRejectingLeavesIt() {
        plantWithThreeSchedules()
        val alarm = { WateringReminders.pendingAlarms(context)[1L] }
        fun awaitAlarm(expected: Pair<Long, Long>) {
            compose.waitUntil("an alarm for $expected, found ${alarm()}", 10_000) { alarm() == expected }
        }
        // Due today at 08:00: the reminder is at 09:00 Seoul time.
        awaitAlarm(day("2027-01-12") to ms("2027-01-12T00:00:00Z"))
        tap("open-suggestions")
        tap("soil-wet")
        tap("suggestion-reject-watering")
        waitForGone("suggestion-change-watering")
        assertEquals(day("2027-01-12") to ms("2027-01-12T00:00:00Z"), alarm())
        tap("back")
        tap("open-suggestions")
        tap("soil-wet")
        tap("suggestion-approve-watering")
        waitForText("suggestion-message", "물주기 주기를 10일로")
        awaitAlarm(day("2027-01-15") to ms("2027-01-15T00:00:00Z"))
    }
}
