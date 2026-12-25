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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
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

    /** N-1: today's list shows the plant, and the notice about the reminders. */
    private fun assertPlantAndNoticeOnToday() {
        compose.awaitTag("notifications-blocked", 20_000)
        compose.onNodeWithText(TITLE_NOTIFICATIONS_BLOCKED).assertIsDisplayed()
        compose.node("notifications-blocked").assertTextEquals(MESSAGE_NOTIFICATIONS_BLOCKED)
        compose.node("today-item-1").assertTextContains("몬스테라")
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
        compose.awaitTag("today-empty", 20_000)
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.tap("edit-schedule")
        compose.pickInterval(3)
        compose.pickDay("schedule-next-day", LeafdamEnvironment.clock.todayEpochDay())
        compose.tap("save")
        // Not saveSchedule: the permission is asked for once the sheet is gone, and under the system dialog the
        // app has no nodes to look at. The sheet moves on the test's clock, so without this wait it never leaves.
        compose.waitUntil("the schedule form closing", 20_000) {
            compose.onAllNodesWithTag("schedule").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        denyInTheSystemDialog()

        // N-2: the denial neither blocks nor undoes the save.
        compose.awaitText("detail-next-due", "오늘 물주기", 20_000)
        assertFalse(WateringReminders.canPost(context))

        // N-1: the plant is on today's list, with the notice and the way to the settings above it.
        compose.openTab(Tab.TODAY)
        assertPlantAndNoticeOnToday()
        val settings = Instrumentation.ActivityMonitor(
            IntentFilter(Settings.ACTION_APP_NOTIFICATION_SETTINGS),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            true,
        )
        instrumentation.addMonitor(settings)
        try {
            compose.tap("notification-settings")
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
        assertPlantAndNoticeOnToday()
        assertTrue(
            "still not granted",
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED,
        )
    }
}
