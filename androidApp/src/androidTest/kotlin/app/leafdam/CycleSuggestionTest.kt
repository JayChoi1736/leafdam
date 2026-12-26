package app.leafdam

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Cycle suggestions through the real activity and Room file (docs/care-suggestions.md): the soil pick,
 * each suggestion with its reason, 현재 일정 유지 saving nothing, 이 제안 적용 saving at once and surviving a restart,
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

    /** What the card of [key] says to a screen reader: the interval and the next day, each before and after. */
    private fun assertChange(key: String, interval: Pair<String, String>, next: Pair<String, String>) {
        compose.node("suggestion-change-$key").assertTextEquals("이전 ${interval.first}, 변경 후 ${interval.second}")
        compose.node("suggestion-next-$key").assertTextEquals("이전 ${next.first}, 변경 후 ${next.second}")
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
        compose.node("suggestions-no-schedule").assertTextEquals("먼저 관리 일정을 정해 주세요")
        for (soil in listOf("dry", "moist", "wet", "compacted")) assertNoTag("soil-$soil")
        compose.tap("back")
        compose.node("detail-no-schedule").assertIsDisplayed()

        // The button leads to the first schedule, and once it is there the page goes on with the soil.
        compose.tap("open-suggestions")
        compose.tap("suggestion-add-schedule")
        compose.pickInterval(7)
        compose.pickDay("schedule-next-day", day("2027-01-12"))
        compose.tap("save")
        compose.awaitGone("schedule")
        compose.node("suggestion-plant").assertTextEquals("몬스테라")
        compose.node("soil-dry").assertIsDisplayed()
    }

    @Test
    fun rejectingSavesNothingAndApprovingSavesAtOnceAndSurvivesARestart() {
        plantWithThreeSchedules()
        compose.tap("open-suggestions")
        compose.node("suggestion-plant").assertTextEquals("몬스테라")
        compose.node("suggestion-intro")
            .assertTextEquals("계절과 최근에 돌본 날짜도 함께 살펴요. 제안을 적용하기 전에는 일정이 바뀌지 않아요.")
        compose.node("soil-dry").assertTextEquals("말라 있어요")
        compose.node("soil-moist").assertTextEquals("촉촉해요")
        compose.node("soil-wet").assertTextEquals("축축해요")
        compose.node("soil-compacted").assertTextEquals("굳어서 물이 잘 안 빠져요")
        assertNoTag("suggestion-condition")
        compose.node("suggestion-show").assertIsNotEnabled()
        compose.answerSoil("wet")

        // Winter, wet soil on the due day: watering +1/3; winter fertilizing to 60 days; nothing for repotting.
        compose.node("suggestion-condition").assertTextEquals("흙이 축축해요 · 겨울")
        assertChange("watering", "7일마다" to "10일마다", "1월 12일 (화)" to "1월 15일 (금)")
        compose.node("suggestion-reason-watering")
            .assertTextEquals("물 줄 날인데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 천천히 말라 물 주는 간격을 3분의 1 늘려 보세요.")
        assertChange("fertilizing", "30일마다" to "60일마다", "1월 17일 (일)" to "2월 16일 (화)")
        compose.node("suggestion-reason-fertilizing").assertTextEquals(
            "겨울(12~2월)에는 식물이 천천히 자라요. 지금보다 비료를 덜 주도록 간격을 60일로 늘려 보세요. 봄이 되면 비료 일정에서 다시 줄일 수 있어요.",
        )
        compose.node("suggestion-approve-watering").assertContentDescriptionEquals("물주기 제안 적용")
        compose.node("suggestion-reject-watering").assertContentDescriptionEquals("현재 물주기 일정 유지")
        compose.node("suggestion-approve-fertilizing").assertContentDescriptionEquals("비료 제안 적용")
        compose.node("suggestion-reject-fertilizing").assertContentDescriptionEquals("현재 비료 일정 유지")
        assertNoTag("suggestion-change-repotting")
        assertNoTag("suggestions-none")

        // 현재 일정 유지: only that card goes, the schedule stays as it was, also after a restart.
        compose.tap("suggestion-reject-watering")
        compose.awaitText("snackbar", "물주기 일정은 그대로 뒀어요.")
        compose.awaitGone("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        compose.node("suggestion-change-fertilizing").assertIsDisplayed()
        compose.tap("back")
        assertWateringUnchanged()
        restart()
        compose.openPlant(1)
        assertWateringUnchanged()

        // Leaving the screen forgot the answer: the same suggestion comes again. Applying the fertilizing saves it.
        compose.askSuggestions("wet")
        assertChange("watering", "7일마다" to "10일마다", "1월 12일 (화)" to "1월 15일 (금)")
        compose.tap("suggestion-approve-fertilizing")
        compose.awaitText("snackbar", "비료 간격을 60일로 바꿨어요. 다음 예정일은 2월 16일이에요.")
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
        compose.askSuggestions("compacted")
        compose.node("suggestion-condition").assertTextEquals("흙이 굳어서 물이 잘 안 빠져요 · 겨울")
        assertChange("repotting", "12일마다" to "9일마다", "1월 13일 (수)" to "1월 12일 (화)")
        compose.node("suggestion-reason-repotting")
            .assertTextEquals("흙이 굳고 물이 잘 안 빠지면 분갈이할 때가 가까워졌다는 뜻이에요. 간격을 4분의 1 줄여 다음 분갈이를 앞당겨 보세요.")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        compose.tap("suggestion-approve-repotting")
        compose.awaitText("snackbar", "분갈이 간격을 9일로 바꿨어요. 다음 예정일은 1월 12일이에요.")
        compose.awaitGone("suggestion-change-repotting")

        // Every suggestion is answered: the page shows the schedules as they are now.
        compose.node("suggestions-answered").assertIsDisplayed()
        for ((kind, now) in listOf("watering" to "7일마다 · 1월 12일 (화)", "fertilizing" to "60일마다 · 2월 16일 (화)", "repotting" to "9일마다 · 1월 12일 (화)")) {
            assertEquals(listOf(now), compose.textsOf("suggestions-schedule-$kind"))
        }
        assertNoTag("suggestions-none")
        compose.tap("dismiss")
        assertCare("detail-care-interval-repotting", "9일마다", "detail-care-repotting", "오늘 분갈이")
        compose.openTab(Tab.TODAY)
        compose.node("today-care-repotting-1").assertTextContains("오늘 분갈이")

        // Reopened with nothing answered, moist soil has no suggestion either.
        compose.openPlant(1)
        compose.askSuggestions("moist")
        compose.node("suggestions-none").assertTextEquals("지금 주기로 돌봐도 좋아요")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-change-fertilizing")
        assertNoTag("suggestion-change-repotting")

        // Another answer about the soil asks the rules again.
        compose.tap("change-soil")
        compose.node("soil-moist").assertIsSelected()
        compose.answerSoil("wet")
        compose.node("suggestion-change-watering").assertIsDisplayed()
    }

    @Test
    fun anActivityRecreationKeepsTheSoilAndTheAnsweredKinds() {
        plantWithThreeSchedules()
        compose.askSuggestions("wet")
        compose.tap("suggestion-reject-watering")
        compose.awaitGone("suggestion-change-watering")

        scenario!!.recreate()

        compose.node("suggestion-condition").assertTextEquals("흙이 축축해요 · 겨울")
        assertChange("fertilizing", "30일마다" to "60일마다", "1월 17일 (일)" to "2월 16일 (화)")
        assertNoTag("suggestion-change-watering")
        assertNoTag("suggestion-approve-watering")
        assertNoTag("suggestions-none")

        // Leaving the screen forgets both.
        compose.tap("back")
        compose.tap("open-suggestions")
        compose.awaitTag("suggestion-intro")
        assertNoTag("suggestion-condition")
        compose.node("suggestion-show").assertIsNotEnabled()
        compose.answerSoil("wet")
        compose.node("suggestion-change-watering").assertIsDisplayed()
    }

    @Test
    fun aScheduleChangedUnderneathIsNotOverwrittenByTheSuggestion() {
        plantWithThreeSchedules()
        compose.askSuggestions("wet")
        assertChange("watering", "7일마다" to "10일마다", "1월 12일 (화)" to "1월 15일 (금)")

        // Another screen or device changes the watering schedule while the suggestion is on screen.
        runBlocking {
            WateringScheduleRepository(LeafdamEnvironment.database(context)).save(WateringSchedule(1, 5, day("2027-01-20")))
        }
        compose.tap("suggestion-approve-watering")
        compose.node("suggestion-stale").assertTextEquals("제안은 적용하지 않았어요. 지금 일정을 확인해 주세요.")
        assertTrue("물주기 일정이 먼저 바뀌었어요" in compose.textsOf(APP_ROOT_TAG))
        compose.awaitGone("suggestion-change-watering")
        compose.node("suggestion-change-fertilizing").assertIsDisplayed()

        // The notice leads to the schedule as it is now.
        compose.tap("suggestion-open-schedule")
        compose.awaitDay("schedule-next-day", "1월 20일 수요일, 8일 뒤")
        compose.closeSheet()
        compose.awaitGone("suggestion-stale")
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
        compose.askSuggestions("wet")
        compose.tap("suggestion-reject-watering")
        compose.awaitGone("suggestion-change-watering")
        assertEquals(day("2027-01-12") to ms("2027-01-12T00:00:00Z"), alarm())
        compose.tap("back")
        compose.askSuggestions("wet")
        compose.tap("suggestion-approve-watering")
        compose.awaitText("snackbar", "물주기 간격을 10일로")
        awaitAlarm(day("2027-01-15") to ms("2027-01-15T00:00:00Z"))
    }
}
