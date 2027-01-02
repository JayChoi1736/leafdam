package app.leafdam

import android.content.res.Configuration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import java.io.File
import java.io.FileInputStream
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

private fun shell(command: String): String {
    val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return fd.use { FileInputStream(it.fileDescriptor).use { output -> output.readBytes().decodeToString().trim() } }
}

/**
 * Runs [block] on the smallest phone the app is drawn for, 360dp wide, with a [fontScale] of 1.5 and
 * the real keyboard. At the default [densityDpi] neither 12dp nor the width is a round number of pixels.
 */
internal fun onSmallScreen(width: Int = 945, height: Int = 2100, densityDpi: Int = 420, fontScale: Float = 1.5f, block: () -> Unit) {
    val keyboard = shell("settings get secure show_ime_with_hard_keyboard")
    try {
        shell("settings put secure show_ime_with_hard_keyboard 1")
        shell("settings put system font_scale $fontScale")
        shell("wm size ${width}x$height")
        shell("wm density $densityDpi")
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext.resources
        fun Configuration.isSmall() = screenWidthDp == 360 && this.densityDpi == densityDpi && this.fontScale == fontScale
        val until = System.currentTimeMillis() + 10_000
        while (!resources.configuration.isSmall() && System.currentTimeMillis() < until) Thread.sleep(50)
        assertTrue("the small screen is on: ${resources.configuration}", resources.configuration.isSmall())
        block()
    } finally {
        shell("wm density reset")
        shell("wm size reset")
        shell("settings put system font_scale 1.0")
        if (keyboard == "null") shell("settings delete secure show_ime_with_hard_keyboard") else shell("settings put secure show_ime_with_hard_keyboard $keyboard")
    }
}

/** The node tagged [tag] shows all of itself: nothing of it is scrolled out of sight. */
private fun ComposeTestRule.isWhole(tag: String): Boolean =
    onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().let { it.boundsInWindow.height >= it.size.height - 1 }

internal fun ComposeTestRule.awaitWhole(tag: String) {
    awaitTag(tag)
    waitUntil("all of '$tag' on the screen", 10_000) { isWhole(tag) }
}

/** Waits until the lower edge of the field tagged [tag] is in sight: the cursor is there after typing. */
internal fun ComposeTestRule.awaitEnd(tag: String) {
    waitUntil("the end of '$tag' on the screen", 10_000) {
        val field = onNodeWithTag(tag).fetchSemanticsNode()
        val seen = field.boundsInWindow
        seen.height > 0 && seen.bottom >= field.positionInWindow.y + field.size.height - 1
    }
}

/** Waits until the keyboard is open and everything tagged [tags] is whole on the screen above it. */
internal fun ComposeTestRule.awaitAboveKeyboard(scenario: ActivityScenario<MainActivity>, vararg tags: String) {
    var seen = "nothing"
    fun allAbove(): Boolean {
        var top = 0
        var open = false
        scenario.onActivity { activity ->
            val window = activity.window.decorView
            val insets = ViewCompat.getRootWindowInsets(window) ?: return@onActivity
            open = insets.isVisible(WindowInsetsCompat.Type.ime())
            top = window.height - insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        }
        val nodes = tags.associateWith { onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode() }
        seen = "keyboard ${if (open) "from $top" else "closed"}; " +
            nodes.entries.joinToString { (tag, node) -> "$tag shows ${node.boundsInWindow} of ${node.size}" }
        return open && nodes.all { (tag, node) -> isWhole(tag) && node.boundsInWindow.bottom <= top }
    }
    tags.forEach { awaitTag(it) }
    try {
        waitUntil(10_000) { allAbove() }
    } catch (e: Throwable) {
        throw AssertionError("not all above the keyboard: $seen", e)
    }
}

/** What large text on a narrow phone must not take away: the button that goes on, and room for a finger. */
class SmallScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val savedConfig = LeafdamEnvironment.serverConfig
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:9", "test-anon-key") // nothing listens there
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
    }

    @After
    fun cleanUp() {
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        context.deleteSharedPreferences(ThemePreferences.PREFS_NAME)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private fun launched(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use(block)

    @Test
    fun signingInKeepsTheFieldInUseAndTheButtonAboveTheKeyboard() = onSmallScreen {
        launched { app ->
            for (theme in listOf("theme-light", "theme-dark")) {
                compose.openTab(Tab.SETTINGS)
                compose.tap("theme-mode")
                compose.tap(theme)
                compose.awaitGone("theme-sheet")
                compose.tap("open-account")
                compose.awaitAboveKeyboard(app, "account-email-input", "sign-in")

                compose.onNodeWithTag("account-email-input").performTextInput("bad")
                compose.onNodeWithTag("account-email-input").performImeAction()
                compose.onNodeWithTag("account-password").assertIsFocused().performTextInput("12345")
                compose.awaitAboveKeyboard(app, "account-password", "sign-in")

                compose.onNodeWithTag("account-password").performImeAction()
                compose.awaitTag("account-password-error")
                compose.onNodeWithTag("account-email-input").assertIsFocused()
                compose.awaitAboveKeyboard(app, "account-email-input", "account-email-input-error", "sign-in")

                compose.type("account-email-input", "leaf@example.com")
                compose.awaitGone("account-email-input-error")
                compose.onNodeWithTag("sign-in").performClick()
                compose.onNodeWithTag("account-password").assertIsFocused()
                compose.awaitAboveKeyboard(app, "account-password", "account-password-error", "sign-in")

                repeat(2) { // the same words again are as new as the first time
                    compose.type("account-password", "123456")
                    compose.onNodeWithTag("sign-in").performClick()
                    compose.awaitWhole("account-message")
                }
                compose.tap("back")
            }
        }
    }

    @Test
    fun theStartPageShowsEveryWayInWhole() = onSmallScreen {
        LeafdamEnvironment.serverConfig = LeafdamEnvironment.serverConfig.copy(googleWebClientId = "1234-test.apps.googleusercontent.com")
        launched {
            compose.openAccount()
            for (tag in listOf("google-sign-in", "email-sign-in-open", "sign-in-later")) compose.awaitWhole(tag)
        }
    }

    @Test
    fun thePlantAndGrowthFormsKeepTheFieldInUseAndTheButtonAboveTheKeyboard() = onSmallScreen {
        launched { app ->
            compose.openTab(Tab.PLANTS)
            compose.tap("add-plant")
            compose.awaitAboveKeyboard(app, "plant-name", "next")
            compose.tap("next")
            compose.awaitAboveKeyboard(app, "plant-name", "plant-name-error", "next")
            compose.type("plant-name", "몬스테라")
            compose.onNodeWithTag("plant-name").performImeAction()
            compose.awaitTag("step-2")
            compose.awaitAboveKeyboard(app, "plant-location", "next")
            compose.goToStep(3)
            compose.goToStep(4)
            compose.tap("save-without-schedule")

            compose.awaitTag("detail-name")
            compose.tap("add-growth")
            compose.tap("save")
            compose.awaitAboveKeyboard(app, "growth-memo", "growth-memo-error", "save")
        }
    }

    /** The day and the photo are in sight first; the keyboard comes with the memo, and back to it after a rotation. */
    @Test
    fun aGrowthFormOpensWithoutTheKeyboardAndKeepsTheCursorWhereItWasPut() = onSmallScreen {
        launched { app ->
            fun chooseADayAndNoPhoto(day: Long) {
                compose.pickDay("growth-date", day)
                compose.tap("pick-photo")
                compose.tap("sheet-close")
                compose.awaitGone("photo-sheet")
            }
            compose.addPlant("몬스테라")
            compose.openPlant(1)
            compose.tap("add-growth")
            compose.awaitWhole("growth-date")
            compose.awaitWhole("pick-photo")
            compose.onNodeWithTag("growth-memo").assertIsNotFocused()
            compose.node("growth-memo").performClick()
            compose.awaitAboveKeyboard(app, "growth-memo", "save")
            compose.onNodeWithTag("growth-memo").assertIsFocused().performTextInput("새 잎")

            // Back in the memo, which may be out of sight below the pickers; more lines than fit above the keyboard.
            chooseADayAndNoPhoto(TODAY - 1)
            val memo = "새 잎" + "\n물 300ml".repeat(12)
            compose.onNodeWithTag("growth-memo").assertIsFocused().performTextInput(memo.removePrefix("새 잎"))
            compose.awaitEnd("growth-memo")
            compose.awaitAboveKeyboard(app, "save")

            app.recreate()
            compose.awaitTag("growth-memo")
            compose.waitForIdle()
            compose.onNodeWithTag("growth-memo").assertIsFocused()
            chooseADayAndNoPhoto(TODAY - 2)
            compose.onNodeWithTag("growth-memo").assertIsFocused().assertTextEquals(memo)
            compose.tap("save")

            compose.awaitText("growth-0", "1월 10일")
            compose.tap("growth-0")
            compose.awaitWhole("growth-date")
            compose.onNodeWithTag("growth-memo").assertIsNotFocused().performSemanticsAction(SemanticsActions.RequestFocus)
            compose.awaitAboveKeyboard(app, "save")
            compose.awaitEnd("growth-memo")
            compose.onNodeWithTag("growth-memo").assertIsFocused().performTextInput(", 끝")
            compose.tap("save")
            compose.awaitText("growth-0", "$memo, 끝")

            // Near its limit the memo is counted, in sight of who writes it.
            compose.tap("add-growth")
            compose.node("growth-memo").performClick()
            compose.onNodeWithTag("growth-memo").performTextInput("잎 ".repeat(940))
            compose.awaitText("growth-memo-count", "1,879/2,000")
            compose.awaitAboveKeyboard(app, "growth-memo-count", "save")
        }
    }

    @Test
    fun aFailedSaveIsToldInSightAndTheFormGoesOnFromThere() = onSmallScreen {
        launched {
            compose.addPlant("몬스테라")
            compose.setWatering(1, 7, TODAY)

            // The longest schedule form: the day was changed, so it offers the saved one.
            compose.tap("edit-schedule")
            compose.pickInterval(14)
            compose.pickDay("schedule-next-day", TODAY + 3)
            whileWritesFail("watering_schedules") {
                repeat(2) { // the same words again are as new as the first time
                    compose.node("interval-14") // up here the end of the form is out of sight
                    compose.tap("save")
                    compose.awaitWhole("save-error")
                }
            }
            compose.node("interval-14").assertIsSelected()
            compose.awaitDay("schedule-next-day", "1월 15일 금요일, 3일 뒤")
            compose.submitSchedule()
            compose.awaitText("detail-interval", "14일마다")

            compose.tapInPlantMenu("edit-plant")
            compose.type("plant-location", "거실")
            whileWritesFail("plants") {
                compose.tap("save")
                compose.awaitWhole("save-error")
            }
            compose.node("plant-location").assertTextEquals("거실")
            compose.tap("save")
            compose.awaitText("detail-location", "거실")

            val memo = List(20) { "새 잎" }.joinToString("\n")
            compose.tap("add-growth")
            compose.type("growth-memo", memo)
            whileWritesFail("growth_records") {
                compose.tap("save")
                compose.awaitWhole("save-error")
            }
            compose.node("growth-memo").assertTextEquals(memo)
            compose.tap("save")
            compose.awaitText("growth-0", memo)
        }
    }

    @Test
    fun aFailedAnswerOnThePlantPagesIsToldInSight() = onSmallScreen {
        launched {
            compose.addPlant("몬스테라")
            compose.openPlant(1)
            for ((type, interval) in listOf("fertilizing" to 30, "repotting" to 12)) {
                compose.tap("edit-care-$type")
                compose.saveSchedule(interval, TODAY + 1)
                compose.awaitText("detail-care-interval-$type", "${interval}일마다")
            }

            // The second of two suggestions, its button far below what the page says.
            compose.askSuggestions("compacted")
            whileWritesFail("care_schedules") {
                compose.tap("suggestion-approve-repotting")
                compose.awaitWhole("suggestion-message")
            }
            compose.tap("suggestion-approve-repotting")
            compose.awaitText("snackbar", "분갈이 간격을 9일로 바꿨어요.")
            compose.tap("back")

            whileWritesFail("plants") {
                compose.tapInPlantMenu("delete-plant")
                compose.tap("confirm-delete-plant")
                compose.awaitWhole("plant-message")
            }
            compose.tap("confirm-delete-plant") // the question stays open with what went wrong
            compose.awaitTag("plants-empty")
        }
    }

    @Test
    fun everyDayOfTheCalendarHasRoomForAFinger() {
        for ((width, densityDpi) in listOf(945 to 420, 1080 to 480, 801 to 356)) {
            wipe()
            onSmallScreen(width, height = width * 20 / 9, densityDpi) {
                launched {
                    compose.addPlant("몬스테라")
                    compose.openPlant(1)
                    compose.tap("edit-schedule")
                    compose.tap("schedule-next-day")
                    compose.awaitTag("day-$TODAY")
                    compose.waitForIdle()
                    val days = compose.onAllNodes(DAY).fetchSemanticsNodes()
                    assertEquals("days of January", 31, days.size)
                    val least = (48 * densityDpi + 159) / 160 // 48dp, rounded up to a whole pixel
                    val small = days.filter { it.size.width < least || it.size.height < least }
                    assertEquals("days under $least px at $densityDpi dpi", emptyList<String>(), small.map { "${it.config[SemanticsProperties.TestTag]} ${it.size}" })
                    val cut = days.filter { it.boundsInWindow.height > 0 && it.boundsInWindow.width < it.size.width }
                    assertEquals("days cut off at the side", emptyList<String>(), cut.map { "${it.config[SemanticsProperties.TestTag]} ${it.boundsInWindow}" })
                }
            }
        }
    }

    private companion object {
        val DAY = SemanticsMatcher("a day of the calendar") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("day-") == true }
    }
}
