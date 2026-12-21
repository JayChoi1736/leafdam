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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import org.junit.After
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

    /** Screens read Room on IO after they compose; every helper waits for [tag] first. */
    private fun waitForTag(tag: String) {
        compose.waitUntil("a node tagged '$tag'", 10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForGone(tag: String) {
        compose.waitUntil("no node tagged '$tag'", 10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }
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

    private fun setCare(type: String, interval: String, nextIn: String) {
        tap("edit-care-$type")
        type("schedule-interval", interval)
        type("schedule-next-in", nextIn)
        tap("save")
    }

    @Test
    fun schedulesShowInTodaysListAndCompletingAndCancellingSurviveARestart() {
        launch()
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        text("detail-care-fertilizing").assertTextEquals("비료 일정이 아직 없어요.")
        text("detail-care-repotting").assertTextEquals("분갈이 일정이 아직 없어요.")
        text("care-history-empty").assertIsDisplayed()

        // Each type has its own limit: 366 days is too long for fertilizing, 1095 is fine for repotting.
        setCare("fertilizing", "366", "")
        text("schedule-interval-error").assertTextEquals("비료 주기는 1~365 사이의 숫자(일)로 입력해 주세요.")
        text("schedule-next-in-error").assertTextEquals("다음 비료는 0~365 사이의 숫자(일 후)로 입력해 주세요. 0은 오늘입니다.")
        type("schedule-interval", "30")
        type("schedule-next-in", "0")
        tap("save")
        text("detail-care-fertilizing").assertTextEquals("비료: 30일마다 · 다음 2027-01-12 (오늘)")
        setCare("repotting", "1095", "3")
        text("detail-care-repotting").assertTextEquals("분갈이: 1095일마다 · 다음 2027-01-15 (3일 후)")
        text("detail-no-schedule").assertIsDisplayed() // watering stays unset
        tap("back")

        // Today: the fertilizing only; watering has nothing to do.
        text("today-empty").assertIsDisplayed()
        text("today-care-fertilizing-1").assertTextContains("몬스테라").assertTextContains("비료 오늘 · 2027-01-12 (오늘)")
        waitForGone("today-care-repotting-1")

        // 완료: recorded, the next one 30 days from today, gone from today's list.
        tap("care-done-fertilizing-1")
        waitForText("action-message", "비료 완료로 기록했어요")
        text("action-message").assertTextEquals(
            "몬스테라: 비료 완료로 기록했어요. 다음 비료 2027-02-11. 잘못 눌렀다면 식물 상세에서 취소할 수 있어요.",
        )
        waitForGone("today-care-fertilizing-1")

        // Kept across a restart.
        restart()
        waitForTag("plant-item-1")
        waitForGone("today-care-fertilizing-1")
        tap("plant-item-1")
        text("detail-care-fertilizing").assertTextEquals("비료: 30일마다 · 다음 2027-02-11 (30일 후)")
        text("care-history-0").assertTextEquals("2027-01-12 · 비료 완료")

        // Cancel asks first and names the date that opens again.
        tap("cancel-care-fertilizing")
        text("care-cancel-question").assertTextContains("다음 비료: 2027-02-11 → 2027-01-12", substring = true)
        tap("dismiss-care-cancel")
        waitForGone("care-cancel-question")
        text("detail-care-fertilizing").assertTextContains("다음 2027-02-11", substring = true)
        tap("cancel-care-fertilizing")
        tap("confirm-care-cancel")
        waitForText("care-history-0", "취소됨")
        text("care-history-0").assertTextEquals("2027-01-12 · 비료 완료 · 취소됨")
        text("detail-care-fertilizing").assertTextEquals("비료: 30일마다 · 다음 2027-01-12 (오늘)")
        waitForGone("cancel-care-fertilizing")
        tap("back")
        text("today-care-fertilizing-1").assertTextContains("비료 오늘 · 2027-01-12 (오늘)")

        // Three days later (WD-7): the repotting is due and the open fertilizing is overdue (WD-6), oldest first.
        now.set(ms("2027-01-14T23:00:00Z"))
        leaveAndReturn()
        compose.onNodeWithText("오늘 할 일 · 2027-01-15").assertIsDisplayed()
        text("today-care-fertilizing-1").assertTextContains("비료 연체 · 2027-01-12 (3일 지남)")
        text("today-care-repotting-1").assertTextContains("분갈이 오늘 · 2027-01-15 (오늘)")
        tap("care-done-repotting-1")
        waitForText("action-message", "다음 분갈이 2030-01-14")
        waitForGone("today-care-repotting-1")
        text("today-care-fertilizing-1").assertIsDisplayed()

        restart()
        tap("plant-item-1")
        text("detail-care-repotting").assertTextEquals("분갈이: 1095일마다 · 다음 2030-01-14 (1095일 후)")
        text("care-history-0").assertTextEquals("2027-01-15 · 분갈이 완료")
        text("care-history-1").assertTextEquals("2027-01-12 · 비료 완료 · 취소됨")
    }
}
