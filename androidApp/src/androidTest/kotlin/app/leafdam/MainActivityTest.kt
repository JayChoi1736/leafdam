package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.ERROR_GROWTH_EMPTY
import app.leafdam.ui.ERROR_GROWTH_FUTURE
import app.leafdam.ui.ERROR_INTERVAL
import app.leafdam.ui.ERROR_NEXT_IN
import app.leafdam.ui.MESSAGE_PHOTO_DENIED
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_UNREADABLE
import app.leafdam.ui.plantDeleteQuestion
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Drives the real activity and the real Room file. "Now" and the zone are injected through
 * LeafdamEnvironment.clock so dates are fixed: 2027-01-11T23:00Z is 2027-01-12 08:00 in Seoul
 * and 2027-01-11 15:00 in Los Angeles (watering-date-timezone-rules TZ-01).
 */
class MainActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = AtomicLong(ms("2027-01-11T23:00:00Z"))
    private val zone = AtomicReference(TimeZone.of("Asia/Seoul"))
    private var scenario: ActivityScenario<MainActivity>? = null

    /** The system zone before a test changed it with [shell]; restored afterwards. */
    private var savedZone: String? = null

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }.trim()
    }

    @Before
    fun freshInstall() {
        // Reminders are not under test here; granting keeps the first-save permission dialog out of the way.
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.clock = AppClock({ now.get() }, { zone.get() })
    }

    @After
    fun cleanUp() {
        savedZone?.let { shell("cmd alarm set-timezone $it") }
        scenario?.close()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        kotlinx.coroutines.runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Closes the activity and the database, then opens both again from the file on disk. */
    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeDatabase()
        launch()
    }

    /** Leaves the app and comes back, as after changing the zone in system settings. */
    private fun leaveAndReturn() {
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
    }

    /**
     * Screens read Room on IO after they compose (the plant detail shows nothing until its data
     * arrives), and Compose's idle sync does not wait for that. So every helper waits for [tag] first.
     */
    private fun waitForTag(tag: String) {
        compose.waitUntil("a node tagged '$tag'", 10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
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

    private fun addPlant(name: String, location: String) {
        tap("add-plant")
        type("plant-name", name)
        type("plant-location", location)
        tap("save")
    }

    private fun setSchedule(plantId: Long, interval: String, nextIn: String) {
        tap("plant-item-$plantId")
        tap("edit-schedule")
        type("schedule-interval", interval)
        type("schedule-next-in", nextIn)
        tap("save")
        tap("back")
    }

    @Test
    fun launchShowsEmptyStates() {
        launch()
        compose.onNodeWithTag(APP_ROOT_TAG).assertIsDisplayed()
        compose.onNodeWithText(APP_NAME).assertIsDisplayed()
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-12")).assertIsDisplayed()
        text("today-empty").assertIsDisplayed()
        text("plants-empty").assertIsDisplayed()
    }

    @Test
    fun registerEditScheduleTodayAndRestartKeepEveryValue() {
        launch()

        // Blank name: error on the field, nothing stored.
        tap("add-plant")
        type("plant-name", "   ")
        tap("save")
        text("plant-name-error").assertTextEquals(ERROR_BLANK_NAME)
        compose.onNodeWithContentDescription("식물 이름 (필수)").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        tap("cancel")
        text("plants-empty").assertIsDisplayed()

        // Register.
        addPlant("몬스테라", "거실")
        text("plant-item-1").assertTextContains("몬스테라").assertTextContains("장소: 거실").assertTextContains("물주기 일정 없음")
        text("today-empty").assertIsDisplayed()

        // Edit name and location from the detail screen.
        tap("plant-item-1")
        text("detail-name").assertTextEquals("몬스테라")
        text("detail-location").assertTextEquals("장소: 거실")
        text("detail-no-schedule").assertIsDisplayed()
        tap("edit-plant")
        type("plant-name", "몬스테라 델리시오사")
        type("plant-location", "베란다")
        tap("save")
        text("detail-name").assertTextEquals("몬스테라 델리시오사")
        text("detail-location").assertTextEquals("장소: 베란다")

        // Invalid schedule input shows both errors and saves nothing.
        tap("edit-schedule")
        type("schedule-interval", "0")
        tap("save")
        text("schedule-interval-error").assertTextEquals(ERROR_INTERVAL)
        text("schedule-next-in-error").assertTextEquals(ERROR_NEXT_IN)
        type("schedule-interval", "abc")
        type("schedule-next-in", "-1")
        tap("save")
        text("schedule-interval-error").assertTextEquals(ERROR_INTERVAL)
        text("schedule-next-in-error").assertTextEquals(ERROR_NEXT_IN)

        // Valid schedule: every 3 days, next today (2027-01-12 in Seoul).
        type("schedule-interval", "3")
        type("schedule-next-in", "0")
        tap("save")
        text("detail-interval").assertTextEquals("주기: 3일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-12 (오늘)")
        tap("back")
        text("today-item-1").assertTextContains("몬스테라 델리시오사").assertTextContains("오늘 물주기")

        // Change the schedule: every 5 days, next in 2 days. It leaves today's list.
        tap("plant-item-1")
        tap("edit-schedule")
        text("schedule-current").assertTextEquals("현재 다음 물주기: 2027-01-12 (오늘)")
        type("schedule-interval", "5")
        type("schedule-next-in", "2")
        tap("save")
        text("detail-interval").assertTextEquals("주기: 5일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-14 (2일 후)")
        tap("back")
        text("today-empty").assertIsDisplayed()
        text("plant-item-1").assertTextContains("다음 물주기 2027-01-14 (2일 후)")

        // Interval only (next left blank) keeps the due date.
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "7")
        tap("save")
        text("detail-interval").assertTextEquals("주기: 7일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-14 (2일 후)")
        tap("back")

        // Restart: activity and database reopened from the file.
        restart()
        text("plant-item-1")
            .assertTextContains("몬스테라 델리시오사")
            .assertTextContains("장소: 베란다")
            .assertTextContains("다음 물주기 2027-01-14 (2일 후)")
        text("today-empty").assertIsDisplayed()
        tap("plant-item-1")
        text("detail-interval").assertTextEquals("주기: 7일마다")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-14 (2일 후)")
    }

    @Test
    fun todayListIsRecomputedForTheCurrentZoneWhenReturningToTheApp() {
        launch()
        addPlant("몬스테라", "")
        setSchedule(1, "3", "0") // due 2027-01-12, today in Seoul
        text("today-item-1").assertTextContains("오늘 물주기")

        // Same instant in Los Angeles is 2027-01-11: not due yet (WD-1 current zone).
        zone.set(TimeZone.of("America/Los_Angeles"))
        leaveAndReturn()
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-11")).performScrollTo().assertIsDisplayed()
        text("today-empty").assertIsDisplayed()
        text("plant-item-1").assertTextContains("다음 물주기 2027-01-12 (내일)")

        // Back to Seoul: due again. The stored date never moved.
        zone.set(TimeZone.of("Asia/Seoul"))
        leaveAndReturn()
        text("today-item-1").assertTextContains("오늘 물주기")

        // Two days later and still open: stays in the list as overdue (WD-6).
        now.set(ms("2027-01-14T01:00:00Z"))
        leaveAndReturn()
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-14")).performScrollTo().assertIsDisplayed()
        text("today-item-1").assertTextContains("물주기 · 예정일 2027-01-12, 2일 지남")

        // Survives a restart unchanged.
        restart()
        text("today-item-1").assertTextContains("물주기 · 예정일 2027-01-12, 2일 지남")
    }

    /** Waits for Room work started by a tap: until the node [tag] shows [value]. */
    private fun waitForText(tag: String, value: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(value) } == true
            }
        }
    }

    private fun waitForGone(tag: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }
    }

    // --- WD-7: today recomputed at once while a screen stays open ------------------------------

    @Test
    fun midnightWhileTheListStaysOpenRecomputesTodayOverdueAndNextDue() {
        // Seoul 2027-01-11 23:59:59. The clock stands still, so the next-midnight check repeats every second.
        now.set(ms("2027-01-11T14:59:59Z"))
        launch()
        addPlant("몬스테라", "")
        addPlant("스투키", "")
        addPlant("고무나무", "")
        setSchedule(1, "3", "0") // due 01-11
        setSchedule(2, "3", "1") // due 01-12
        setSchedule(3, "3", "2") // due 01-13
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-11")).performScrollTo().assertIsDisplayed()
        text("today-item-1").assertTextContains("오늘 물주기")
        compose.onNodeWithTag("today-item-2").assertDoesNotExist()
        text("plant-item-2").assertTextContains("다음 물주기 2027-01-12 (내일)")
        text("plant-item-3").assertTextContains("다음 물주기 2027-01-13 (2일 후)")

        // Midnight passes with the list open: no resume, no restart, no broadcast (MN-01).
        now.set(ms("2027-01-11T15:00:00Z")) // Seoul 2027-01-12 00:00:00
        waitForText("today-item-2", "오늘 물주기")
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-12")).performScrollTo().assertIsDisplayed()
        text("today-item-1").assertTextContains("물주기 · 예정일 2027-01-11, 1일 지남") // WD-6: stays until closed
        compose.onNodeWithTag("today-item-3").assertDoesNotExist()
        text("plant-item-1").assertTextContains("다음 물주기 2027-01-11 (1일 지남)")
        text("plant-item-2").assertTextContains("다음 물주기: 오늘")
        text("plant-item-3").assertTextContains("다음 물주기 2027-01-13 (내일)")
    }

    @Test
    fun zoneChangeWhileAScreenStaysOpenRecomputesAtOnce() {
        // A real system zone change below must differ from the current one, whatever the emulator started with.
        savedZone = shell("getprop persist.sys.timezone").ifBlank { "GMT" }
        shell("cmd alarm set-timezone Asia/Seoul")
        launch() // Seoul 2027-01-12 08:00
        addPlant("몬스테라", "")
        setSchedule(1, "3", "0") // due 01-12, today in Seoul
        tap("plant-item-1")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-12 (오늘)")

        // The zone changes while the detail screen stays open. Only the system TIMEZONE_CHANGED broadcast
        // can trigger this: the next Seoul midnight is 16 hours and the one-minute check 60 s away.
        zone.set(TimeZone.of("America/Los_Angeles"))
        shell("cmd alarm set-timezone America/Los_Angeles")
        waitForText("detail-next-due", "(내일)")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-12 (내일)")
        tap("back")
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-11")).performScrollTo().assertIsDisplayed()
        text("today-empty").assertIsDisplayed()
        text("plant-item-1").assertTextContains("다음 물주기 2027-01-12 (내일)")

        // Back to Seoul while the list stays open.
        zone.set(TimeZone.of("Asia/Seoul"))
        shell("cmd alarm set-timezone Asia/Seoul")
        waitForText("today-item-1", "오늘 물주기")
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.onNode(hasText("오늘 할 일") and hasText("2027-01-12")).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun completeSnoozeAndSkipFromTodayListAreKeptInHistoryAcrossRestart() {
        launch()
        addPlant("몬스테라", "")
        addPlant("스투키", "")
        addPlant("고무나무", "")
        for (id in 1L..3L) setSchedule(id, "3", "0") // all due 2027-01-12, today in Seoul

        tap("done-1")
        waitForText("action-message", "몬스테라 물주기를 완료했어요. 다음 물주기: 2027-01-15.")
        waitForGone("today-item-1")
        tap("snooze-2")
        waitForText("action-message", "스투키 물주기를 미뤘어요. 다음 물주기: 2027-01-13.")
        tap("skip-3")
        waitForText("action-message", "고무나무 물주기를 건너뛰었어요. 다음 물주기: 2027-01-15.")
        waitForGone("today-item-3")
        text("today-empty").assertIsDisplayed()
        text("plant-item-1").assertTextContains("다음 물주기 2027-01-15 (3일 후)")
        text("plant-item-2").assertTextContains("다음 물주기 2027-01-13 (내일)")
        text("plant-item-3").assertTextContains("다음 물주기 2027-01-15 (3일 후)")

        restart()
        text("today-empty").assertIsDisplayed()
        val expected = mapOf(1L to "2027-01-12 · 완료", 2L to "2027-01-12 · 미루기", 3L to "2027-01-12 · 건너뛰기")
        for ((id, line) in expected) {
            tap("plant-item-$id")
            text("history-0").assertTextEquals(line)
            compose.onNodeWithTag("history-1").assertDoesNotExist()
            tap("back")
        }

        // The snoozed one is due the next day in Seoul.
        now.set(ms("2027-01-12T23:00:00Z"))
        leaveAndReturn()
        text("today-item-2").assertTextContains("오늘 물주기")
    }

    @Test
    fun doubleTapOnOneWateringStoresOneEvent() {
        launch()
        addPlant("몬스테라", "")
        setSchedule(1, "3", "0")

        // Two taps delivered before the screen can recompose.
        compose.onNodeWithTag("done-1").performScrollTo().performTouchInput {
            click()
            click()
        }
        waitForGone("today-item-1")
        tap("plant-item-1")
        text("history-0").assertTextEquals("2027-01-12 · 완료")
        compose.onNodeWithTag("history-1").assertDoesNotExist()
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-15 (3일 후)")
    }

    @Test
    fun correctionAndCancelAskFirstThenRecomputeTodayAndNextDue() {
        launch()
        addPlant("몬스테라", "")
        setSchedule(1, "3", "0")
        tap("done-1")
        waitForGone("today-item-1")

        tap("plant-item-1")
        text("history-0").assertTextEquals("2027-01-12 · 완료")
        tap("edit-event")
        text("edit-target").assertTextEquals("고칠 기록: 2027-01-12 · 완료")
        text("edit-current-due").assertTextEquals("현재 다음 물주기: 2027-01-15")

        // Picking a change only asks; backing out writes nothing.
        tap("choose-skipped")
        text("confirm-question").assertTextEquals(
            "'완료' 기록을 '건너뛰기'로 정정할까요? 기록 날짜는 그대로예요. 다음 물주기: 2027-01-15 → 2027-01-15",
        )
        tap("dismiss")
        compose.onNodeWithTag("confirm-question").assertDoesNotExist()
        tap("dismiss")
        text("history-0").assertTextEquals("2027-01-12 · 완료")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-15 (3일 후)")

        // Correct to snooze: action day 2027-01-12 + 1.
        tap("edit-event")
        tap("choose-snoozed")
        text("confirm-question").assertTextContains("다음 물주기: 2027-01-15 → 2027-01-13", substring = true)
        tap("confirm")
        waitForText("history-0", "정정됨")
        text("history-0").assertTextEquals("2027-01-12 · 미루기 · 정정됨")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-13 (내일)")

        // Cancel: the watering of the 12th opens again and is back in today's list.
        tap("edit-event")
        tap("choose-cancel")
        text("confirm-question").assertTextContains("2027-01-12 회차가 다시 열려요.", substring = true)
        tap("confirm")
        waitForText("history-0", "취소됨")
        text("history-0").assertTextEquals("2027-01-12 · 미루기 · 정정됨 · 취소됨")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-12 (오늘)")
        compose.onNodeWithTag("edit-event").assertDoesNotExist()
        tap("back")
        text("today-item-1").assertTextContains("오늘 물주기")

        // Kept after restart; the reopened watering can be recorded again a minute later.
        restart()
        text("today-item-1").assertTextContains("오늘 물주기")
        now.addAndGet(60_000)
        tap("skip-1")
        waitForGone("today-item-1")
        tap("plant-item-1")
        text("history-0").assertTextEquals("2027-01-12 · 건너뛰기")
        text("history-1").assertTextEquals("2027-01-12 · 미루기 · 정정됨 · 취소됨")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-15 (3일 후)")
    }

    // --- Growth records (docs/growth-records.md) ----------------------------------------------

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val insertedImages = mutableListOf<Uri>()

    /**
     * Stands in for the system photo picker: the app's real PickVisualMedia launch is caught here
     * and answered with [answer], as the picker would answer. Nothing else is intercepted.
     */
    private class PickerStub : Instrumentation.ActivityMonitor() {
        @Volatile
        var answer: Instrumentation.ActivityResult? = null
        val launches = AtomicInteger()

        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            val pickerActions = setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)
            if (intent.action !in pickerActions) return null
            launches.incrementAndGet()
            return checkNotNull(answer) { "No picker answer set" }
        }
    }

    private val picker = PickerStub()

    @Before
    fun installPicker() {
        instrumentation.addMonitor(picker)
        File(context.filesDir, "growth-photos").deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    @After
    fun removePicker() {
        instrumentation.removeMonitor(picker)
        insertedImages.forEach { context.contentResolver.delete(it, null, null) }
        File(context.filesDir, "growth-photos").deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    private fun insertImage(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-ui-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        insertedImages += uri
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return uri
    }

    private fun answerPicked(uri: Uri) {
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun answerCanceled() {
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
    }

    private fun keptPhotoFiles(): List<File> = File(context.filesDir, "growth-photos").listFiles()?.toList().orEmpty()

    @Test
    fun growthPhotoPickSurvivesCancelDenialUnreadableItemRecreateAndRestart() {
        launch()
        addPlant("몬스테라", "")
        setSchedule(1, "3", "0")
        tap("done-1")
        waitForGone("today-item-1")

        tap("plant-item-1")
        text("growth-empty").assertIsDisplayed()
        tap("add-growth")
        text("growth-date").assertTextEquals("2027-01-12")
        type("growth-memo", "새 잎 2장")

        // Canceled picker: nothing changes, no message.
        answerCanceled()
        tap("pick-photo")
        compose.waitUntil(5_000) { picker.launches.get() == 1 }
        compose.waitForIdle()
        text("growth-no-photo").assertIsDisplayed()
        compose.onNodeWithTag("growth-message").assertDoesNotExist()
        text("growth-memo").assertTextEquals("새 잎 2장")

        // Access denied (READ_CONTACTS never granted): message, memo kept, no photo.
        answerPicked(Uri.parse("content://com.android.contacts/contacts/1/photo"))
        tap("pick-photo")
        waitForText("growth-message", MESSAGE_PHOTO_DENIED)
        text("growth-no-photo").assertIsDisplayed()
        text("growth-memo").assertTextEquals("새 잎 2장")

        // Picked item gone before it could be read.
        val gone = insertImage()
        context.contentResolver.delete(gone, null, null)
        insertedImages.remove(gone)
        answerPicked(gone)
        tap("pick-photo")
        waitForText("growth-message", MESSAGE_PHOTO_UNREADABLE)
        text("growth-no-photo").assertIsDisplayed()
        text("growth-memo").assertTextEquals("새 잎 2장")

        // A readable photo is copied at once and shown.
        val source = insertImage()
        answerPicked(source)
        tap("pick-photo")
        waitForTag("growth-form-photo")
        compose.onNodeWithTag("growth-message").assertDoesNotExist()
        assertEquals(4, picker.launches.get())

        // Recreating the activity (rotation, process restore) keeps memo, date and the picked photo.
        scenario!!.recreate()
        text("growth-memo").assertTextEquals("새 잎 2장")
        text("growth-date").assertTextEquals("2027-01-12")
        waitForTag("growth-form-photo")

        tap("save")
        waitForText("growth-0", "새 잎 2장")
        text("growth-0").assertTextContains("2027-01-12 · 사진 1장").assertTextContains("새 잎 2장")
        waitForTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)

        // The original disappears and the app restarts: the copy, the memo and watering remain.
        context.contentResolver.delete(source, null, null)
        insertedImages.remove(source)
        restart()
        tap("plant-item-1")
        text("growth-0").assertTextContains("2027-01-12 · 사진 1장").assertTextContains("새 잎 2장")
        waitForTag("growth-photo-0")
        text("history-0").assertTextEquals("2027-01-12 · 완료")
        text("detail-next-due").assertTextEquals("다음 물주기: 2027-01-15 (3일 후)")

        // The copy itself is lost: the record and watering stay, the photo says it cannot be opened.
        keptPhotoFiles().forEach { it.delete() }
        restart()
        tap("plant-item-1")
        waitForTag("growth-photo-0-missing")
        text("growth-0").assertTextContains("새 잎 2장").assertTextContains(MESSAGE_PHOTO_MISSING)
        text("history-0").assertTextEquals("2027-01-12 · 완료")
    }

    @Test
    fun aMemoOf4000CharactersIsSavedAndEditedAndOneMoreIsRefused() {
        launch()
        addPlant("몬스테라", "")
        tap("plant-item-1")
        tap("add-growth")
        val longest = "가".repeat(4000)
        type("growth-memo", longest + "나")
        tap("save")
        text("growth-memo-error").assertTextEquals("메모는 4000자까지 쓸 수 있어요.")
        type("growth-memo", longest)
        tap("save")
        waitForText("growth-0", longest)

        tap("growth-0")
        text("growth-memo").assertTextEquals(longest)
        val edited = "나".repeat(4000)
        type("growth-memo", edited)
        tap("save")
        waitForText("growth-0", edited)
    }

    @Test
    fun growthRecordsAreValidatedEditedAndKeptPerPlant() {
        launch()
        addPlant("몬스테라", "")
        addPlant("스투키", "")

        tap("plant-item-1")
        tap("add-growth")
        type("growth-memo", "   ")
        tap("save")
        text("growth-memo-error").assertTextEquals(ERROR_GROWTH_EMPTY)
        type("growth-date", "2027-01-13")
        type("growth-memo", "물 300ml")
        tap("save")
        text("growth-date-error").assertTextEquals(ERROR_GROWTH_FUTURE)
        type("growth-date", "2027-01-10")
        tap("save")
        waitForText("growth-0", "물 300ml")
        text("growth-0").assertTextEquals("2027-01-10", "물 300ml")
        tap("back")

        // The other plant has none of it.
        tap("plant-item-2")
        text("growth-empty").assertIsDisplayed()
        tap("back")

        // Edit: change the memo and attach a photo.
        tap("plant-item-1")
        tap("growth-0")
        text("growth-memo").assertTextEquals("물 300ml")
        type("growth-memo", "물 300ml, 새 잎")
        answerPicked(insertImage())
        tap("pick-photo")
        waitForTag("growth-form-photo")
        tap("save")
        waitForText("growth-0", "수정됨")
        text("growth-0").assertTextContains("2027-01-10 · 사진 1장 · 수정됨").assertTextContains("물 300ml, 새 잎")
        assertEquals(1, keptPhotoFiles().size)

        // Replace the photo, then cancel: the saved photo stays and the unsaved pick is dropped.
        tap("growth-0")
        answerPicked(insertImage())
        tap("pick-photo")
        compose.waitUntil(5_000) { picker.launches.get() == 2 }
        waitForTag("growth-form-photo")
        tap("cancel")
        waitForTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)
        assertEquals(emptyList<String>(), File(context.cacheDir, "growth-photo-staging").list()?.toList().orEmpty())

        // Remove the photo: the memo stays and the copy is deleted.
        tap("growth-0")
        tap("remove-photo")
        text("growth-no-photo").assertIsDisplayed()
        tap("save")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("growth-photo-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        text("growth-0").assertTextEquals("2027-01-10 · 수정됨", "물 300ml, 새 잎")
        assertEquals(emptyList<File>(), keptPhotoFiles())

        restart()
        tap("plant-item-1")
        text("growth-0").assertTextEquals("2027-01-10 · 수정됨", "물 300ml, 새 잎")
        tap("back")
        tap("plant-item-2")
        text("growth-empty").assertIsDisplayed()
    }

    @Test
    fun deletingAPlantAsksFirstAndTakesItsScheduleHistoryRecordsAndPhotosAway() {
        launch()
        addPlant("몬스테라", "거실")
        addPlant("스투키", "")
        setSchedule(1, "7", "0")
        tap("done-1")
        waitForTag("today-empty")
        tap("plant-item-1")
        tap("add-growth")
        type("growth-memo", "새 잎")
        answerPicked(insertImage())
        tap("pick-photo")
        waitForTag("growth-form-photo")
        tap("save")
        waitForTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)

        // The question names the plant and what goes with it; 그만두기 keeps everything.
        tap("delete-plant")
        text("delete-plant-question").assertTextEquals(plantDeleteQuestion("몬스테라"))
        tap("dismiss-delete-plant")
        waitForTag("history-0")
        waitForTag("growth-0")

        tap("delete-plant")
        tap("confirm-delete-plant")
        waitForTag("plant-item-2")
        assertEquals(0, compose.onAllNodesWithTag("plant-item-1", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(emptyList<File>(), keptPhotoFiles())

        // Gone after a restart too, and the other plant keeps nothing of it.
        restart()
        waitForTag("plant-item-2")
        assertEquals(0, compose.onAllNodesWithTag("plant-item-1", useUnmergedTree = true).fetchSemanticsNodes().size)
        tap("plant-item-2")
        text("history-empty").assertIsDisplayed()
        text("growth-empty").assertIsDisplayed()
    }

    /** docs/design.md, Section: the rule is drawn 24dp under the element before it, on home and on the detail. */
    @Test
    fun aSectionRuleSitsTwentyFourDpUnderTheElementBeforeIt() {
        launch()
        addPlant("몬스테라", "거실")
        assertEquals(24f, dpBetween(text("today-empty"), sectionRule("내 식물")), 1f)
        // With server settings the way to the account stands between the title and the first section.
        if (compose.onAllNodesWithTag("open-account").fetchSemanticsNodes().isEmpty()) {
            assertEquals(24f, dpBetween(compose.onNode(isHeading() and hasText(APP_NAME)), sectionRule("오늘 할 일")), 1f)
        }
        tap("plant-item-1")
        assertEquals(24f, dpBetween(text("detail-location"), sectionRule("물주기 일정")), 1f)
        assertEquals(24f, dpBetween(text("add-growth"), sectionRule("식물 삭제")), 1f)
        tap("back")
        setSchedule(1, "7", "0")
        tap("done-1")
        assertEquals(24f, dpBetween(text("action-message"), sectionRule("오늘 할 일")), 1f)
    }

    /** docs/design.md, Title: the next element starts 12dp under a screen's title. */
    @Test
    fun theNextElementStartsTwelveDpUnderAScreenTitle() {
        launch()
        addPlant("몬스테라", "거실")
        tap("plant-item-1")
        assertEquals(12f, dpBetween(text("detail-name"), text("detail-location")), 1f)
    }

    private fun sectionRule(section: String) = compose.onNode(isHeading() and hasText(section))

    /** Places before clipping, since the lower element may still be under the screen's lower edge. */
    private fun dpBetween(elementAbove: SemanticsNodeInteraction, elementBelow: SemanticsNodeInteraction): Float {
        val above = elementAbove.fetchSemanticsNode()
        val below = elementBelow.fetchSemanticsNode()
        return (below.positionInRoot.y - above.positionInRoot.y - above.size.height) / context.resources.displayMetrics.density
    }

    /** docs/design.md, BackButton: a 24dp chevron pointing left before the label, which is all a screen reader gets. */
    @Test
    fun theWayBackShowsAChevronPointingLeftBeforeItsLabel() {
        launch()
        addPlant("몬스테라", "거실")
        tap("plant-item-1")
        val back = text("back").assertTextEquals("목록으로")
        val shot = back.captureToImage().asAndroidBitmap()
        val dp = context.resources.displayMetrics.density
        val paper = shot.getPixel(0, 0) shr 16 and 0xFF

        /** Whether something is drawn within 1dp of the point [x] dp from the left edge and [y] dp under the middle. */
        fun drawn(x: Int, y: Int): Boolean {
            val reach = dp.toInt()
            val centerX = (x * dp).toInt()
            val centerY = shot.height / 2 + (y * dp).toInt()
            return (centerX - reach..centerX + reach).any { px ->
                (centerY - reach..centerY + reach).any { py -> kotlin.math.abs((shot.getPixel(px, py) shr 16 and 0xFF) - paper) > 64 }
            }
        }
        // The icon box starts after the button's 12dp inset: the point is at 21dp, both ends at 27dp, 6dp up and down.
        assertEquals(
            "point, upper end, lower end, then the three places a chevron pointing right would use",
            listOf(true, true, true, false, false, false),
            listOf(drawn(21, 0), drawn(27, -6), drawn(27, 6), drawn(27, 0), drawn(21, -6), drawn(21, 6)),
        )

        tap("back")
        waitForTag("plant-item-1")
    }
}
