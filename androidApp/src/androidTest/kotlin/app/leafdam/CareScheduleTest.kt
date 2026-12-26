package app.leafdam

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.ui.ERROR_INTERVAL
import app.leafdam.ui.ERROR_NEXT_DAY
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Fertilizing and repotting through the real activity and Room file (docs/care-schedules.md):
 * the schedule form with each type's limit, today's list, 완료 and its cancel from the plant
 * detail, and both kept across a restart. Dates as in [MainActivityTest]: 2027-01-12 08:00 in Seoul.
 */
class CareScheduleTest {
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

    private fun leaveAndReturn() {
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
    }

    /** Opens the interval sheet and, from the usual interval [from], holds + until it stops at [max] days. */
    private fun holdToLongestInterval(from: Int, max: Int) {
        compose.tap("interval-other")
        compose.tap("interval-sheet-$from")
        val more = compose.node("interval-more")
        more.performTouchInput { down(center) }
        compose.waitUntil("an interval of $max days", 60_000) {
            compose.mainClock.advanceTimeBy(100) // a held button steps on this clock
            compose.textsOf("interval-days") == listOf("${max}일")
        }
        more.performTouchInput { up() }
        more.assertIsNotEnabled()
    }

    /** Waits first: the detail stays on screen behind the form and reads the saved schedule a moment later. */
    private fun assertCare(type: String, interval: String, due: String) {
        compose.awaitText("detail-care-$type", due)
        compose.node("detail-care-$type").assertTextEquals(due)
        assertEquals(listOf(interval), compose.textsOf("detail-care-interval-$type"))
    }

    @Test
    fun schedulesShowInTodaysListAndCompletingAndCancellingSurviveARestart() {
        launch()
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.node("detail-care-fertilizing").assertTextEquals("비료 일정이 없어요.")
        compose.node("detail-care-repotting").assertTextEquals("분갈이 일정이 없어요.")
        compose.openHistory()
        compose.node("history-empty").assertIsDisplayed()
        compose.tap("back")

        // Each type has its own limit: fertilizing stops at 365 days, repotting at 1095.
        compose.tap("edit-care-fertilizing")
        compose.tap("save")
        compose.node("interval-error").assertTextEquals(ERROR_INTERVAL)
        compose.node("schedule-next-day-error").assertTextEquals(ERROR_NEXT_DAY)
        holdToLongestInterval(from = 60, max = 365)
        compose.tap("interval-sheet-30")
        compose.tap("interval-apply")
        compose.awaitGone("interval-sheet")
        compose.pickDay("schedule-next-day", day("2027-01-12"))
        compose.submitSchedule()
        assertCare("fertilizing", "30일마다", "오늘 비료")
        compose.tap("edit-care-repotting")
        holdToLongestInterval(from = 730, max = 1095)
        compose.tap("interval-apply")
        compose.awaitGone("interval-sheet")
        compose.pickDay("schedule-next-day", day("2027-01-15"))
        compose.submitSchedule()
        assertCare("repotting", "3년마다", "다음 분갈이 1월 15일 · 3일 뒤")
        compose.node("detail-no-schedule").assertIsDisplayed() // watering stays unset

        // Today: the fertilizing only; watering has nothing to do.
        compose.openTab(Tab.TODAY)
        compose.node("today-care-fertilizing-1").assertTextContains("몬스테라").assertTextContains("오늘 비료")
        compose.onNodeWithTag("today-item-1").assertDoesNotExist()
        compose.onNodeWithTag("today-care-repotting-1").assertDoesNotExist()

        // 완료: recorded, the next one 30 days from today, gone from today's list.
        compose.tap("care-done-fertilizing-1")
        compose.awaitText("snackbar", "비료 완료")
        compose.node("snackbar").assertTextEquals("몬스테라 비료 완료 · 다음 2월 11일")
        compose.node("snackbar-action").assertTextEquals("되돌리기")
        compose.awaitGone("today-care-fertilizing-1")

        // Kept across a restart.
        restart()
        compose.awaitTag("today-empty")
        compose.onNodeWithTag("today-care-fertilizing-1").assertDoesNotExist()
        compose.openPlant(1)
        assertCare("fertilizing", "30일마다", "다음 비료 2월 11일 · 30일 뒤")
        compose.openHistory()
        compose.node("care-history-0").assertTextEquals("1월 12일 (화)", "비료 줌", "다음 비료는 2월 11일 (목)")

        // Cancel asks first and names the date that opens again.
        compose.tap("cancel-care-fertilizing")
        compose.node("care-cancel-question").assertTextContains("다음 비료가 2월 11일 (목)에서 1월 12일 (화)로 돌아가요.", substring = true)
        compose.tap("dismiss-care-cancel")
        compose.awaitGone("care-cancel-question")
        compose.tap("back")
        compose.node("detail-care-fertilizing").assertTextContains("다음 비료 2월 11일", substring = true)
        compose.openHistory()
        compose.tap("cancel-care-fertilizing")
        compose.tap("confirm-care-cancel")
        compose.awaitText("care-history-0", "취소됨")
        compose.node("care-history-0").assertTextEquals("1월 12일 (화)", "비료 취소", "‘비료 줌’ 기록을 취소했어요", "취소됨")
        compose.tap("history-kind-fertilizing")
        compose.awaitGone("cancel-care-fertilizing")
        compose.tap("back")
        assertCare("fertilizing", "30일마다", "오늘 비료")
        compose.openTab(Tab.TODAY)
        compose.node("today-care-fertilizing-1").assertTextContains("오늘 비료")

        // Three days later (WD-7): the repotting is due and the open fertilizing is overdue (WD-6), oldest first.
        now.set(ms("2027-01-14T23:00:00Z"))
        leaveAndReturn()
        compose.awaitText("today-date", "1월 15일 (금)")
        compose.node("today-care-fertilizing-1").assertTextContains("비료 1월 12일 예정").assertTextContains("3일 지남")
        compose.node("today-care-repotting-1").assertTextContains("오늘 분갈이")
        compose.tap("care-done-repotting-1")
        compose.awaitText("snackbar", "몬스테라 분갈이 완료 · 다음 2030년 1월 14일")
        compose.awaitGone("today-care-repotting-1")
        compose.node("today-care-fertilizing-1").assertIsDisplayed()

        restart()
        compose.openPlant(1)
        assertCare("repotting", "3년마다", "다음 분갈이 2030년 1월 14일 · 1095일 뒤")
        compose.openHistory()
        compose.node("care-history-0").assertTextEquals("1월 15일 (금)", "분갈이함", "다음 분갈이는 2030년 1월 14일 (월)")
        compose.node("care-history-1").assertTextEquals("1월 12일 (화)", "비료 취소", "‘비료 줌’ 기록을 취소했어요", "취소됨")
    }
}
