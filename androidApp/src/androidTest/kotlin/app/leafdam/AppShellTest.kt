package app.leafdam

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.toSize
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.windowColor
import app.leafdam.ui.MESSAGE_UNDONE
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

private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

/** What every screen shares (docs/design.md): tabs, the way back, the theme, sheets and the message with 되돌리기. */
class AppShellTest {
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
        context.deleteSharedPreferences(ThemePreferences.PREFS_NAME)
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Stores [count] plants, each to be watered today, before the app starts. */
    private fun storePlants(count: Int) = runBlocking {
        val database = LeafdamEnvironment.database(context)
        repeat(count) { index ->
            val id = PlantRepository(database).add("식물 ${index + 1}", null).id
            WateringScheduleRepository(database).save(WateringSchedule(id, 3, TODAY))
        }
    }

    private fun background(): Int = compose.onNodeWithTag(APP_ROOT_TAG).captureToImage().toPixelMap().let { it[2, it.height / 2] }.toArgb()

    /** Waits for [tag] to be drawn without scrolling to it, unlike awaitTag: where the list stands is what is under test. */
    private fun awaitDrawn(tag: String) = compose.waitUntil("'$tag' drawn", 10_000) { compose.isShown(tag) }

    @Test
    fun theThemeChoiceShowsAtOnceAndStaysOnThisDevice() {
        launch()
        compose.openTab(Tab.SETTINGS)
        assertEquals(listOf("시스템 설정"), compose.textsOf("theme-current"))
        for ((tag, label, dark) in listOf(Triple("theme-dark", "어둡게", true), Triple("theme-light", "밝게", false), Triple("theme-dark", "어둡게", true))) {
            compose.tap("theme-mode")
            compose.tap(tag)
            compose.awaitGone("theme-sheet")
            assertEquals(listOf(label), compose.textsOf("theme-current"))
            assertEquals(windowColor(dark), background())
        }

        scenario!!.close()
        launch()
        compose.awaitTag("today-date")
        assertEquals(windowColor(dark = true), background())
        compose.openTab(Tab.SETTINGS)
        assertEquals(listOf("어둡게"), compose.textsOf("theme-current"))
    }

    @Test
    fun aListStaysWhereItWasAcrossTabsDetailsAndARotation() {
        storePlants(12)
        launch()
        compose.openTab(Tab.PLANTS)
        val last = "plant-item-12"
        compose.awaitTag(last)
        compose.onNodeWithTag(last).performScrollTo()

        compose.tap(last)
        compose.awaitTag("detail-name")
        compose.systemBack()
        awaitDrawn(last)
        compose.onNodeWithTag(last).assertIsDisplayed()

        compose.tap("tab-today")
        compose.awaitTag("today-date")
        compose.tap("tab-plants")
        awaitDrawn(last)
        compose.onNodeWithTag(last).assertIsDisplayed()

        scenario!!.recreate()
        awaitDrawn(last)
        compose.onNodeWithTag("tab-plants").assertIsSelected()
        compose.onNodeWithTag(last).assertIsDisplayed()

        compose.systemBack()
        compose.awaitTag("today-date")
        compose.onNodeWithTag("tab-today").assertIsSelected()
    }

    @Test
    fun backClosesTheCalendarThenAsksAboutTheDraftThenLeaves() {
        storePlants(1)
        launch()
        compose.openPlant(1)
        compose.tap("edit-schedule")
        compose.tap("schedule-next-day")
        compose.tap("day-${TODAY + 3}")
        compose.systemBack()
        compose.awaitGone("calendar")
        assertEquals(listOf("1월 12일 (화)", "오늘"), compose.textsOf("schedule-next-day"))
        assertFalse(compose.isShown("schedule-keep-day"))

        compose.pickDay("schedule-next-day", TODAY + 3)
        assertEquals(listOf("1월 15일 (금)", "3일 뒤"), compose.textsOf("schedule-next-day"))
        scenario!!.recreate()
        compose.awaitTag("schedule-keep-day")
        assertEquals(listOf("1월 15일 (금)", "3일 뒤"), compose.textsOf("schedule-next-day"))

        compose.systemBack()
        compose.awaitTag("leave-question")
        compose.systemBack() // answers like "계속 편집"
        compose.awaitGone("leave-question")
        assertEquals(listOf("1월 15일 (금)", "3일 뒤"), compose.textsOf("schedule-next-day"))
        compose.tap("sheet-close")
        compose.tap("leave-discard")
        compose.awaitGone("schedule")
        compose.node("detail-next-due").assertTextEquals("오늘 물주기")
        val stored = runBlocking { WateringScheduleRepository(LeafdamEnvironment.database(context)).scheduleFor(1) }
        assertEquals(WateringSchedule(1, 3, TODAY), stored)
    }

    @Test
    fun undoStillWorksAfterARotationAndKeepsTheRecordAsCanceled() {
        storePlants(1)
        launch()
        compose.tap("done-1")
        compose.awaitGone("today-item-1")
        scenario!!.recreate()
        compose.awaitText("snackbar", "식물 1에 물을 줬어요. 다음 물주기는 1월 15일이에요.")
        compose.tap("snackbar-action")
        compose.awaitText("snackbar", MESSAGE_UNDONE)
        compose.awaitTag("today-item-1")
        compose.openPlant(1)
        compose.node("detail-next-due").assertTextEquals("오늘 물주기")
        compose.openHistory()
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "취소됨")
    }

    @Test
    fun typingInAFilledFieldGoesOnAtItsEndAndInAClearedOneStartsOver() {
        storePlants(1)
        launch()
        compose.openPlant(1)
        compose.tapInPlantMenu("edit-plant")
        compose.node("plant-name").performTextInput("호")
        assertEquals(listOf("식물 1호"), compose.textsOf("plant-name"))
        compose.tap("plant-name-clear")
        compose.node("plant-name").performTextInput("식물 1호")
        compose.tap("save")
        compose.awaitText("detail-name", "식물 1호")
    }

    /** They show what the undo would change; the form would even store the old day again. */
    @Test
    fun theScheduleFormAndTheCorrectionScreenWithdrawTheUndo() {
        storePlants(2)
        launch()
        for ((plantId, button) in listOf(1L to "edit-schedule", 2L to "edit-event")) {
            compose.openTab(Tab.TODAY)
            compose.tap("done-$plantId")
            compose.awaitTag("snackbar-action")
            compose.openPlant(plantId)
            if (button == "edit-event") { // the correction screen is reached from 전체 기록
                compose.node("open-history").performSemanticsAction(SemanticsActions.OnClick) // openHistory would wait out a covering message
                compose.awaitTag("history-title")
            }
            compose.awaitTag("snackbar-action")
            compose.node(button).performSemanticsAction(SemanticsActions.OnClick) // the message may cover it for a finger
            compose.awaitGone("snackbar-action", 3_000)
        }
    }

    @Test
    fun theSecondTapOfADoubleTapDoesNotReachTheNextPlant() {
        storePlants(2)
        launch()
        compose.awaitTag("done-1")
        // By hand: waiting for the screen to be idle would run the clock past the moment of a second tap.
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("done-1").performClick()
        compose.waitUntil(10_000) {
            compose.mainClock.advanceTimeByFrame()
            !compose.isShown("today-item-1")
        }
        compose.onNodeWithTag("done-2").assertIsNotEnabled().performTouchInput { click() }
        compose.mainClock.autoAdvance = true
        compose.mainClock.advanceTimeBy(1_000)
        compose.awaitText("snackbar", "식물 1에 물을 줬어요.")
        assertTrue(compose.isShown("today-item-2"))

        compose.tap("done-2")
        compose.awaitText("snackbar", "식물 2에 물을 줬어요.")
    }

    @Test
    fun aTapOnTheMessageDoesNotReachTheButtonBehindIt() {
        storePlants(6)
        launch()
        compose.tap("done-1")
        compose.awaitGone("today-item-1")
        compose.mainClock.advanceTimeBy(1_000)
        val message = compose.onNodeWithTag("snackbar").fetchSemanticsNode().boundsInRoot
        // Not boundsInRoot: it is empty for a button that is still below the screen.
        fun button() = compose.onNodeWithTag("done-4").fetchSemanticsNode().let { Rect(it.positionInRoot, it.size.toSize()) }
        val down = button().center.y - message.center.y
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, down) }
        compose.waitForIdle()
        val hidden = button().intersect(message)
        assertFalse("the button at ${button()} is behind the message at $message", hidden.isEmpty)

        compose.onNodeWithTag(APP_ROOT_TAG).performTouchInput { click(hidden.center) }
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue(compose.isShown("today-item-4"))
        compose.awaitText("snackbar", "식물 1에 물을 줬어요.")
    }
}
