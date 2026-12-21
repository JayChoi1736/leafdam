package app.leafdam

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * NT-01a on the emulator (docs/notification-acceptance-scenarios.md, NP-1 in docs/notifications.md):
 * the first schedule save asks for the notification permission, the user answers "Don't allow" in
 * the real system dialog, and the schedule stays, today's list shows the plant with the notice and
 * "알림 설정 열기" above it, no reminder is shown, and the permission is not asked again after a
 * restart.
 *
 * Revoking a granted runtime permission kills the app's process, and the instrumentation with it,
 * so this needs a process in which the permission was never granted: scripts/e2e_local.sh runs this
 * class first on a fresh install. Anywhere else (another class granted it first) it is skipped.
 */
class NotificationPermissionDeniedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun freshInstallNeverAsked() {
        assumeTrue(
            "notification permission granted earlier in this process; run this class first (scripts/e2e_local.sh)",
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED,
        )
        wipe()
        assertTrue("the first schedule save will ask", WateringReminders.shouldAskPermission(context))
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
    }

    private fun wipe() {
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        runBlocking { WateringReminders.sync(context) } // empty store: cancels the alarms of this test
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil("a node tagged '$tag'", 20_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun tap(tag: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun text(tag: String): String {
        awaitTag(tag)
        return compose.onAllNodesWithTag(tag).fetchSemanticsNodes().joinToString(" | ") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ").orEmpty()
        }
    }

    /** Presses "Don't allow" in the system permission dialog, as the user would. */
    private fun denyInTheSystemDialog() {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val deny = automation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/permission_deny_button")
                ?.firstOrNull()
            if (deny != null) {
                assertTrue("pressing Don't allow", deny.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return
            }
            Thread.sleep(200)
        }
        throw AssertionError("no permission dialog; active window: ${automation.rootInActiveWindow?.packageName}")
    }

    @Test
    fun deniedAtTheFirstScheduleSaveTodayStillShowsThePlantWithTheNotice() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "3")
        type("schedule-next-in", "0")
        tap("save")
        denyInTheSystemDialog()

        // N-2: the denial neither blocks nor undoes the save.
        assertTrue(text("detail-next-due").startsWith("다음 물주기"))
        assertFalse(WateringReminders.canPost(context))
        tap("back")

        // N-1: the plant is on today's list, with the notice and the way to the settings above it.
        assertEquals(MESSAGE_NOTIFICATIONS_BLOCKED, text("notifications-blocked"))
        assertTrue(text("today-item-1").contains("몬스테라"))
        val settings = Instrumentation.ActivityMonitor(
            IntentFilter(Settings.ACTION_APP_NOTIFICATION_SETTINGS),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            true,
        )
        instrumentation.addMonitor(settings)
        try {
            tap("notification-settings")
            compose.waitUntil("the app's notification settings were opened", 10_000) { settings.hits == 1 }
        } finally {
            instrumentation.removeMonitor(settings)
        }

        // A reminder due today has nowhere to go: nothing is shown.
        runBlocking { WateringReminders.sync(context) }
        Thread.sleep(1_000) // posting is handled on the notification service's thread
        val shown = context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.notification.channelId == WateringReminders.CHANNEL_ID }
        assertEquals(emptyList<Any>(), shown)

        // After a restart: the same list and notice, and the permission is not asked a second time (NP-1).
        scenario?.close()
        LeafdamEnvironment.closeDatabase()
        assertFalse(WateringReminders.shouldAskPermission(context))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        assertEquals(MESSAGE_NOTIFICATIONS_BLOCKED, text("notifications-blocked"))
        assertTrue(text("today-item-1").contains("몬스테라"))
        assertTrue(
            "still not granted",
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED,
        )
    }
}
