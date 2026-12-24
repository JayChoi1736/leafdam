package app.leafdam

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
import org.junit.Assert.assertFalse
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

    private fun assertNoTag(tag: String) = assertFalse("no node tagged '$tag'", compose.isShown(tag))

    private fun setCare(type: String, intervalDays: Int, nextDue: String) {
        compose.tap("edit-care-$type")
        compose.saveSchedule(intervalDays, day(nextDue))
        compose.awaitText("detail-care-interval-$type", "${intervalDays}일마다")
    }

    /** The plant 몬스테라 with its three schedules, open on its detail. */
    private fun plantWithThreeSchedules() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 7, day("2027-01-12"))
        compose.awaitText("detail-interval", "7일마다")
        setCare("fertilizing", 30, "2027-01-17")
        setCare("repotting", 12, "2027-01-13")
    }

    /** What the open detail says about one kind of care: how often, and when next. */
    private fun assertCare(intervalTag: String, interval: String, dueTag: String, due: String) {
        compose.awaitTag(intervalTag)
        assertEquals(listOf(interval), compose.textsOf(intervalTag))
        compose.node(dueTag).assertTextEquals(due)
    }

    private fun assertWateringUnchanged() = assertCare("detail-interval", "7일마다", "detail-next-due", "오늘 물주기")

    private fun assertFertilizingApproved() =
        assertCare("detail-care-interval-fertilizing", "60일마다", "detail-care-fertilizing", "다음 비료 2월 16일 · 35일 뒤")

    @Test
    fun aPlantWithoutSchedulesSaysSchedulesComeFirst() {
        launch()
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.tap("open-suggestions")
        compose.node("suggestion-plant").assertTextEquals("몬스테라")
        compose.node("suggestions-no-schedule").assertTextEquals("식물 상세에서 물주기·비료·분갈이 일정을 먼저 설정해 주세요.")
        for (soil in listOf("dry", "moist", "wet", "compacted")) assertNoTag("soil-$soil")
        compose.tap("back")
        compose.node("detail-no-schedule").assertIsDisplayed()
    }

    @Test
    fun rejectingSavesNothingAndApprovingSavesAtOnceAndSurvivesARestart() {
        plantWithThreeSchedules()
        compose.tap("open-suggestions")
        compose.node("suggestion-plant").assertTextEquals("몬스테라")
        compose.node("suggestion-intro")
            .assertTextEquals("흙 상태를 골라 주세요. 계절과 최근 관리 간격을 함께 살펴 주기를 제안해요. 승인하기 전에는 일정이 바뀌지 않아요.")
        compose.node("soil-dry").assertTextEquals("말라 있음")
        compose.node("soil-moist").assertTextEquals("촉촉함")
        compose.node("soil-wet").assertTextEquals("축축함")
        compose.node("soil-compacted").assertTextEquals("굳어서 물이 잘 안 빠짐")
        assertNoTag("suggestion-condition")
        compose.tap("soil-wet")

        // Winter, wet soil on the due day: watering +1/3; winter fertilizing to 60 days; nothing for repotting.
        compose.node("suggestion-condition").assertTextEquals("흙 상태: 축축함 · 계절: 겨울")
        compose.node("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 1월 12일 → 1월 15일")
        compose.node("suggestion-reason-watering")
            .assertTextEquals("물 줄 날이 됐는데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 더디게 말라 주기를 1/3만큼 늘려요.")
        compose.node("suggestion-change-fertilizing").assertTextEquals("비료 주기 30일 → 60일 · 다음 비료 1월 17일 → 2월 16일")
        compose.node("suggestion-reason-fertilizing").assertTextEquals(
            "겨울(12~2월)에는 식물이 거의 자라지 않아 비료를 덜 줘요. 주기가 60일보다 짧아 60일로 늘려요. 봄이 되면 비료 일정 수정에서 다시 줄일 수 있어요.",
        )
        compose.node("suggestion-approve-watering").assertTextEquals("승인")
        compose.node("suggestion-reject-watering").assertTextEquals("거절")
        compose.node("suggestion-approve-fertilizing").assertTextEquals("승인")
        compose.node("suggestion-reject-fertilizing").assertTextEquals("거절")
        assertNoTag("suggestion-change-repotting")
        assertNoTag("suggestions-none")

        // 거절: only that card goes, the schedule stays as it was, also after a restart.
        compose.tap("suggestion-reject-watering")
        compose.awaitText("suggestion-message", "제안을 거절했어요.")
        compose.node("suggestion-message").assertTextEquals("제안을 거절했어요. 물주기 일정은 그대로예요.")
        compose.awaitGone("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        compose.node("suggestion-change-fertilizing").assertIsDisplayed()
        compose.tap("back")
        assertWateringUnchanged()
        restart()
        compose.openPlant(1)
        assertWateringUnchanged()

        // Leaving the screen forgot the answer: the same suggestion comes again. 승인 of the fertilizing saves it.
        compose.tap("open-suggestions")
        compose.tap("soil-wet")
        compose.node("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 1월 12일 → 1월 15일")
        compose.tap("suggestion-approve-fertilizing")
        compose.awaitText("suggestion-message", "비료 주기를 60일로")
        compose.node("suggestion-message").assertTextEquals("비료 주기를 60일로 바꿨어요. 다음 비료 2월 16일.")
        compose.awaitGone("suggestion-change-fertilizing")
        compose.node("suggestion-change-watering").assertIsDisplayed()
        compose.tap("back")
        assertFertilizingApproved()
        assertWateringUnchanged()
        restart()
        compose.openPlant(1)
        assertFertilizingApproved()
        assertCare("detail-care-interval-repotting", "12일마다", "detail-care-repotting", "다음 분갈이 1월 13일 · 내일")

        // Compacted soil: only the repotting, which moves to today and is due in today's list.
        compose.tap("open-suggestions")
        compose.tap("soil-compacted")
        compose.node("suggestion-condition").assertTextEquals("흙 상태: 굳어서 물이 잘 안 빠짐 · 계절: 겨울")
        compose.node("suggestion-change-repotting").assertTextEquals("분갈이 주기 12일 → 9일 · 다음 분갈이 1월 13일 → 1월 12일")
        compose.node("suggestion-reason-repotting")
            .assertTextEquals("흙이 굳어 물이 잘 빠지지 않으면 분갈이할 때가 가까워졌다는 신호예요. 주기를 1/4만큼 줄여 다음 분갈이를 앞당겨요.")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        compose.tap("suggestion-approve-repotting")
        compose.awaitText("suggestion-message", "분갈이 주기를 9일로")
        compose.node("suggestion-message").assertTextEquals("분갈이 주기를 9일로 바꿨어요. 다음 분갈이 1월 12일.")
        compose.awaitGone("suggestion-change-repotting")
        assertNoTag("suggestions-none") // the message says what happened

        // Nothing is left to change for moist soil: the answered kind stays hidden and the others have no rule.
        compose.tap("soil-moist")
        compose.node("suggestions-none").assertTextEquals("바꿀 주기가 없어요.")
        compose.tap("back")
        assertCare("detail-care-interval-repotting", "9일마다", "detail-care-repotting", "오늘 분갈이")
        compose.openTab(Tab.TODAY)
        compose.node("today-care-repotting-1").assertTextContains("오늘 분갈이")

        // Reopened with nothing answered, moist soil has no suggestion either.
        compose.openPlant(1)
        compose.tap("open-suggestions")
        compose.tap("soil-moist")
        compose.node("suggestions-none").assertIsDisplayed()
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        assertNoTag("suggestion-change-repotting")
    }

    @Test
    fun anActivityRecreationKeepsTheSoilAndTheAnsweredKinds() {
        plantWithThreeSchedules()
        compose.tap("open-suggestions")
        compose.tap("soil-wet")
        compose.tap("suggestion-reject-watering")
        compose.awaitGone("suggestion-change-watering")

        scenario!!.recreate()

        compose.node("suggestion-condition").assertTextEquals("흙 상태: 축축함 · 계절: 겨울")
        compose.node("suggestion-change-fertilizing").assertTextEquals("비료 주기 30일 → 60일 · 다음 비료 1월 17일 → 2월 16일")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        assertNoTag("suggestions-none")

        // Leaving the screen forgets both.
        compose.tap("back")
        compose.tap("open-suggestions")
        compose.awaitTag("suggestion-intro")
        assertNoTag("suggestion-condition")
        compose.tap("soil-wet")
        compose.node("suggestion-change-watering").assertIsDisplayed()
    }

    @Test
    fun aScheduleChangedUnderneathIsNotOverwrittenByTheSuggestion() {
        plantWithThreeSchedules()
        compose.tap("open-suggestions")
        compose.tap("soil-wet")
        compose.node("suggestion-change-watering").assertTextEquals("물주기 주기 7일 → 10일 · 다음 물주기 1월 12일 → 1월 15일")

        // Another screen or device changes the watering schedule while the suggestion is on screen.
        runBlocking {
            WateringScheduleRepository(LeafdamEnvironment.database(context)).save(WateringSchedule(1, 5, day("2027-01-20")))
        }
        compose.tap("suggestion-approve-watering")
        compose.awaitText("suggestion-message", "그 사이 물주기 일정이 바뀌어")
        compose.node("suggestion-message").assertTextEquals("그 사이 물주기 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요.")
        compose.awaitGone("suggestion-change-watering")
        compose.node("suggestion-change-fertilizing").assertIsDisplayed()
        compose.tap("back")
        assertCare("detail-interval", "5일마다", "detail-next-due", "다음 물주기 1월 20일 · 8일 뒤")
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
        compose.tap("open-suggestions")
        compose.tap("soil-wet")
        compose.tap("suggestion-reject-watering")
        compose.awaitGone("suggestion-change-watering")
        assertEquals(day("2027-01-12") to ms("2027-01-12T00:00:00Z"), alarm())
        compose.tap("back")
        compose.tap("open-suggestions")
        compose.tap("soil-wet")
        compose.tap("suggestion-approve-watering")
        compose.awaitText("suggestion-message", "물주기 주기를 10일로")
        awaitAlarm(day("2027-01-15") to ms("2027-01-15T00:00:00Z"))
    }
}
