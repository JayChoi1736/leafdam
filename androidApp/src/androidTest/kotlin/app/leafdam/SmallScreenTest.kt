package app.leafdam

import android.content.res.Configuration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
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
 * Runs [block] on the smallest phone the app is drawn for, 360dp wide, with a font scale of 1.5 and
 * the real keyboard. At the default [densityDpi] neither 12dp nor the width is a round number of pixels.
 */
internal fun onSmallScreen(width: Int = 945, height: Int = 2100, densityDpi: Int = 420, block: () -> Unit) {
    val keyboard = shell("settings get secure show_ime_with_hard_keyboard")
    try {
        shell("settings put secure show_ime_with_hard_keyboard 1")
        shell("settings put system font_scale 1.5")
        shell("wm size ${width}x$height")
        shell("wm density $densityDpi")
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext.resources
        fun Configuration.isSmall() = screenWidthDp == 360 && this.densityDpi == densityDpi && fontScale == 1.5f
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

                compose.type("account-password", "123456")
                compose.onNodeWithTag("sign-in").performClick()
                compose.awaitWhole("account-message")
                compose.tap("back")
            }
        }
    }

    @Test
    fun thePlantAndGrowthFormsKeepTheFieldInUseAndTheButtonAboveTheKeyboard() = onSmallScreen {
        launched { app ->
            compose.openTab(Tab.PLANTS)
            compose.tap("add-plant")
            compose.awaitAboveKeyboard(app, "plant-name", "save")
            compose.tap("save")
            compose.awaitAboveKeyboard(app, "plant-name", "plant-name-error", "save")
            compose.type("plant-name", "몬스테라")
            compose.onNodeWithTag("plant-name").performImeAction()
            compose.awaitAboveKeyboard(app, "plant-location", "save")
            compose.tap("save")
            compose.awaitTag("tab-plants")

            compose.openPlant(1)
            compose.tap("add-growth")
            compose.tap("save")
            compose.awaitAboveKeyboard(app, "growth-memo", "growth-memo-error", "save")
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
