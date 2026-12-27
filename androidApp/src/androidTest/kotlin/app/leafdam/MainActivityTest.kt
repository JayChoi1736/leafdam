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
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.MAX_GROWTH_PHOTO_BYTES
import app.leafdam.data.PhotoPick
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.ERROR_GROWTH_EMPTY
import app.leafdam.ui.ERROR_INTERVAL
import app.leafdam.ui.ERROR_NEXT_DAY
import app.leafdam.ui.MESSAGE_PHOTO_DENIED
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_UNREADABLE
import app.leafdam.ui.MESSAGE_PLANT_ADDED
import app.leafdam.ui.MESSAGE_PLANT_ADDED_WITHOUT_PHOTO
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.PLANT_DELETE_LOSS_HERE
import app.leafdam.ui.firstPhotoMessage
import app.leafdam.ui.pickMessage
import app.leafdam.ui.plantDeleteQuestion
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

    private fun day(iso: String) = LocalDate.parse(iso).toEpochDays()

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }.trim()
    }

    @Before
    fun freshInstall() {
        // Reminders are not under test here; granting keeps the first-save permission dialog out of the way.
        allowNotifications()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        context.deleteSharedPreferences(PlacePreferences.PREFS_NAME)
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

    /** Waits first: the detail stays on screen behind the schedule form and reads the saved schedule a moment later. */
    private fun assertWatering(interval: String, due: String) {
        compose.awaitText("detail-interval", interval)
        compose.awaitText("detail-next-due", due)
        compose.node("detail-next-due").assertTextEquals(due)
        assertEquals(listOf(interval), compose.textsOf("detail-interval"))
    }

    private fun rowsIn(table: String): Int = countRows(context, "SELECT COUNT(*) FROM $table")

    @Test
    fun launchShowsEmptyStates() {
        launch()
        compose.onNodeWithTag(APP_ROOT_TAG).assertIsDisplayed()
        compose.onNode(isHeading() and hasText(APP_NAME)).assertIsDisplayed()
        compose.node("tab-today").assertIsSelected()
        compose.node("today-date").assertIsDisplayed().assertTextEquals("1월 12일 (화)")
        compose.node("today-empty").assertIsDisplayed()
        compose.openTab(Tab.PLANTS)
        compose.node("plants-empty").assertIsDisplayed()
    }

    @Test
    fun registerEditScheduleTodayAndRestartKeepEveryValue() {
        launch()

        // Blank name: error on the field, the step stays, nothing stored.
        compose.startPlant("   ")
        compose.tap("next")
        compose.node("plant-name-error").assertTextEquals(ERROR_BLANK_NAME)
        compose.onNodeWithContentDescription("식물 이름").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        compose.awaitTag("step-1")
        compose.tap("back")
        compose.tap("leave-discard")
        compose.node("plants-empty").assertIsDisplayed()

        // Register.
        compose.addPlant("몬스테라", "거실")
        compose.node("plant-item-1").assertTextContains("몬스테라").assertTextContains("거실").assertTextContains("물주기 일정 없음")
        compose.openTab(Tab.TODAY)
        compose.node("today-empty").assertIsDisplayed()

        // Edit name and location from the detail screen.
        compose.openPlant(1)
        compose.node("detail-name").assertTextEquals("몬스테라")
        compose.node("detail-location").assertTextEquals("거실")
        compose.node("detail-no-schedule").assertIsDisplayed()
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-name", "몬스테라 델리시오사")
        compose.type("plant-location", "베란다")
        compose.tap("save")
        compose.node("detail-name").assertTextEquals("몬스테라 델리시오사")
        compose.node("detail-location").assertTextEquals("베란다")

        // Saving with nothing picked shows both errors and stores nothing.
        compose.tap("edit-schedule")
        compose.tap("save")
        compose.node("interval-error").assertTextEquals(ERROR_INTERVAL)
        compose.node("schedule-next-day-error").assertTextEquals(ERROR_NEXT_DAY)
        compose.closeSheet()
        compose.node("detail-no-schedule").assertIsDisplayed()
        assertEquals(0, rowsIn("watering_schedules"))

        // Valid schedule: every 3 days, next today (2027-01-12 in Seoul).
        compose.tap("edit-schedule")
        compose.saveSchedule(3, day("2027-01-12"))
        assertWatering("3일마다", "오늘 물주기")
        compose.openTab(Tab.TODAY)
        compose.node("today-item-1").assertTextContains("몬스테라 델리시오사").assertTextContains("오늘 물주기")

        // Change the schedule: every 5 days, next in 2 days. It leaves today's list.
        compose.openPlant(1)
        compose.tap("edit-schedule")
        compose.awaitDay("schedule-next-day", "1월 12일 화요일, 오늘")
        compose.saveSchedule(5, day("2027-01-14"))
        assertWatering("5일마다", "다음 물주기 1월 14일 · 2일 뒤")
        compose.openTab(Tab.TODAY)
        compose.node("today-empty").assertIsDisplayed()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1").assertTextContains("다음 물주기 1월 14일 · 2일 뒤")

        // Interval only (next day left as it is) keeps the due date.
        compose.openPlant(1)
        compose.tap("edit-schedule")
        compose.pickInterval(7)
        compose.submitSchedule()
        assertWatering("7일마다", "다음 물주기 1월 14일 · 2일 뒤")

        // Restart: activity and database reopened from the file.
        restart()
        compose.node("today-empty").assertIsDisplayed()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1")
            .assertTextContains("몬스테라 델리시오사")
            .assertTextContains("베란다")
            .assertTextContains("다음 물주기 1월 14일 · 2일 뒤")
        compose.openPlant(1)
        assertWatering("7일마다", "다음 물주기 1월 14일 · 2일 뒤")
    }

    @Test
    fun todayListIsRecomputedForTheCurrentZoneWhenReturningToTheApp() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12")) // today in Seoul
        compose.openTab(Tab.TODAY)
        compose.node("today-item-1").assertTextContains("오늘 물주기")

        // Same instant in Los Angeles is 2027-01-11: not due yet (WD-1 current zone).
        zone.set(TimeZone.of("America/Los_Angeles"))
        leaveAndReturn()
        compose.awaitText("today-date", "1월 11일 (월)")
        compose.node("today-empty").assertIsDisplayed()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1").assertTextContains("다음 물주기 1월 12일 · 내일")
        compose.openTab(Tab.TODAY)

        // Back to Seoul: due again. The stored date never moved.
        zone.set(TimeZone.of("Asia/Seoul"))
        leaveAndReturn()
        compose.node("today-item-1").assertTextContains("오늘 물주기")

        // Two days later and still open: stays in the list as overdue (WD-6).
        now.set(ms("2027-01-14T01:00:00Z"))
        leaveAndReturn()
        compose.awaitText("today-date", "1월 14일 (목)")
        compose.node("today-item-1").assertTextContains("물주기 1월 12일 예정").assertTextContains("2일 지남")

        // Survives a restart unchanged.
        restart()
        compose.node("today-item-1").assertTextContains("물주기 1월 12일 예정").assertTextContains("2일 지남")
    }

    // --- WD-7: today recomputed at once while a screen stays open ------------------------------

    @Test
    fun midnightWhileTheListStaysOpenRecomputesTodayOverdueAndNextDue() {
        // Seoul 2027-01-11 23:59:59. The clock stands still, so the next-midnight check repeats every second.
        now.set(ms("2027-01-11T14:59:59Z"))
        launch()
        compose.addPlant("몬스테라")
        compose.addPlant("스투키")
        compose.addPlant("고무나무")
        compose.setWatering(1, 3, day("2027-01-11"))
        compose.setWatering(2, 3, day("2027-01-12"))
        compose.setWatering(3, 3, day("2027-01-13"))
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-2").assertTextContains("다음 물주기 1월 12일 · 내일")
        compose.node("plant-item-3").assertTextContains("다음 물주기 1월 13일 · 2일 뒤")
        compose.openTab(Tab.TODAY)
        compose.node("today-date").assertTextEquals("1월 11일 (월)")
        compose.node("today-item-1").assertTextContains("오늘 물주기")
        compose.onNodeWithTag("today-item-2").assertDoesNotExist()

        // Midnight passes with the list open: no resume, no restart, no broadcast (MN-01).
        now.set(ms("2027-01-11T15:00:00Z")) // Seoul 2027-01-12 00:00:00
        compose.awaitText("today-item-2", "오늘 물주기")
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.node("today-date").assertTextEquals("1월 12일 (화)")
        compose.node("today-item-1").assertTextContains("물주기 1월 11일 예정").assertTextContains("1일 지남") // WD-6: stays until closed
        compose.onNodeWithTag("today-item-3").assertDoesNotExist()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1").assertTextContains("물주기 1월 11일 예정 · 1일 지남")
        compose.node("plant-item-2").assertTextContains("오늘 물주기")
        compose.node("plant-item-3").assertTextContains("다음 물주기 1월 13일 · 내일")
    }

    @Test
    fun zoneChangeWhileAScreenStaysOpenRecomputesAtOnce() {
        // A real system zone change below must differ from the current one, whatever the emulator started with.
        savedZone = shell("getprop persist.sys.timezone").ifBlank { "GMT" }
        shell("cmd alarm set-timezone Asia/Seoul")
        launch() // Seoul 2027-01-12 08:00
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12")) // today in Seoul
        compose.node("detail-next-due").assertTextEquals("오늘 물주기")

        // The zone changes while the detail screen stays open. Only the system TIMEZONE_CHANGED broadcast
        // can trigger this: the next Seoul midnight is 16 hours and the one-minute check 60 s away.
        zone.set(TimeZone.of("America/Los_Angeles"))
        shell("cmd alarm set-timezone America/Los_Angeles")
        compose.awaitText("detail-next-due", "내일")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 12일 · 내일")
        compose.tap("back")
        compose.node("plant-item-1").assertTextContains("다음 물주기 1월 12일 · 내일")
        compose.openTab(Tab.TODAY)
        compose.node("today-date").assertTextEquals("1월 11일 (월)")
        compose.node("today-empty").assertIsDisplayed()

        // Back to Seoul while the list stays open.
        zone.set(TimeZone.of("Asia/Seoul"))
        shell("cmd alarm set-timezone Asia/Seoul")
        compose.awaitText("today-item-1", "오늘 물주기")
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.node("today-date").assertTextEquals("1월 12일 (화)")
    }

    @Test
    fun completeSnoozeAndSkipFromTodayListAreKeptInHistoryAcrossRestart() {
        launch()
        compose.addPlant("몬스테라")
        compose.addPlant("스투키")
        compose.addPlant("고무나무")
        for (id in 1L..3L) compose.setWatering(id, 3, day("2027-01-12")) // today in Seoul

        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitText("snackbar", "몬스테라 물주기 완료 · 다음 1월 15일")
        compose.awaitGone("today-item-1")
        compose.insteadOfWatering(2, "snooze")
        compose.awaitText("snackbar", "스투키 물주기 미룸 · 다음 1월 13일")
        compose.awaitGone("today-item-2")
        compose.insteadOfWatering(3, "skip")
        compose.awaitText("snackbar", "고무나무 물주기 건너뜀 · 다음 1월 15일")
        compose.awaitGone("today-item-3")
        compose.node("today-empty").assertIsDisplayed()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-1").assertTextContains("다음 물주기 1월 15일 · 3일 뒤")
        compose.node("plant-item-2").assertTextContains("다음 물주기 1월 13일 · 내일")
        compose.node("plant-item-3").assertTextContains("다음 물주기 1월 15일 · 3일 뒤")

        restart()
        compose.node("today-empty").assertIsDisplayed()
        val expected = listOf(
            Triple(1L, "물 줌", "1월 15일 (금)"),
            Triple(2L, "물주기 미룸", "1월 13일 (수)"),
            Triple(3L, "물주기 건너뜀", "1월 15일 (금)"),
        )
        for ((id, title, next) in expected) {
            compose.openPlant(id)
            compose.openHistory()
            compose.tap("history-kind-watering")
            compose.node("history-0").assertTextEquals("1월 12일 (화)", title, "다음 물주기는 $next")
            compose.onNodeWithTag("history-1").assertDoesNotExist()
        }

        // The snoozed one is due the next day in Seoul.
        compose.openTab(Tab.TODAY)
        now.set(ms("2027-01-12T23:00:00Z"))
        leaveAndReturn()
        compose.node("today-item-2").assertTextContains("오늘 물주기")
    }

    @Test
    fun doubleTapOnOneWateringStoresOneEvent() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12"))
        compose.openTab(Tab.TODAY)

        // Two taps delivered before the screen can recompose.
        compose.node("done-1").performTouchInput {
            click()
            click()
        }
        compose.awaitGone("today-item-1")
        compose.openPlant(1)
        compose.openHistory()
        compose.tap("history-kind-watering")
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 15일 (금)")
        compose.onNodeWithTag("history-1").assertDoesNotExist()
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 15일 · 3일 뒤")
    }

    @Test
    fun correctionAndCancelAskFirstThenRecomputeTodayAndNextDue() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12"))
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitGone("today-item-1")

        compose.openPlant(1)
        compose.openHistory()
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 15일 (금)")
        compose.tap("edit-event")
        compose.awaitText("edit-target", "완료")
        assertEquals(listOf("완료"), compose.textsOf("edit-target"))
        compose.onNodeWithText("몬스테라 · 1월 12일 (화)").assertIsDisplayed()
        compose.node("edit-current-due").assertTextEquals("다음 물주기는 1월 15일 (금)")

        // Picking a kind asks nothing yet and its button only asks; backing out writes nothing.
        compose.tap("choose-skipped")
        compose.onNodeWithTag("confirm-question").assertDoesNotExist()
        compose.tap("change-event")
        compose.node("confirm-question").assertTextEquals("기록 날짜는 그대로예요. 다음 물주기는 1월 15일 (금)로 같아요.")
        compose.onNodeWithText("물주기 기록을 건너뛰기로 바꿀까요?").assertIsDisplayed()
        compose.tap("dismiss")
        compose.awaitGone("confirm-question")
        compose.tap("back")
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 15일 (금)")
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 15일 · 3일 뒤")

        // Correct to snooze: action day 2027-01-12 + 1.
        compose.openHistory()
        compose.tap("edit-event")
        compose.tap("choose-snoozed")
        compose.tap("change-event")
        compose.node("confirm-question").assertTextContains("다음 물주기가 1월 15일 (금)에서 1월 13일 (수)로 바뀌어요.", substring = true)
        compose.tap("confirm")
        compose.awaitText("history-0", "바뀜")
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물주기 미룸", "다음 물주기는 1월 13일 (수)", "바뀜")
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 13일 · 내일")

        // Cancel: the watering of the 12th opens again and is back in today's list.
        compose.openHistory()
        compose.tap("edit-event")
        compose.tap("choose-cancel")
        compose.node("confirm-question").assertTextContains("다음 물주기가 1월 13일 (수)에서 1월 12일 (화)로 돌아가요.", substring = true)
        compose.tap("confirm")
        compose.awaitText("history-0", "취소됨")
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물주기 취소", "‘물주기 미룸’ 기록을 취소했어요", "바뀜", "취소됨")
        compose.tap("history-kind-watering")
        compose.onNodeWithTag("edit-event").assertDoesNotExist()
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("오늘 물주기")
        compose.openTab(Tab.TODAY)
        compose.node("today-item-1").assertTextContains("오늘 물주기")

        // Kept after restart; the reopened watering can be recorded again a minute later.
        restart()
        compose.node("today-item-1").assertTextContains("오늘 물주기")
        now.addAndGet(60_000)
        compose.insteadOfWatering(1, "skip")
        compose.awaitGone("today-item-1")
        compose.openPlant(1)
        compose.openHistory()
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물주기 건너뜀", "다음 물주기는 1월 15일 (금)")
        compose.node("history-1").assertTextEquals("1월 12일 (화)", "물주기 취소", "‘물주기 미룸’ 기록을 취소했어요", "바뀜", "취소됨")
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 15일 · 3일 뒤")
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

    private fun picture(color: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
    }

    private fun insertImage(bytes: ByteArray = picture(android.graphics.Color.GREEN)): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-ui-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        insertedImages += uri
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
        return uri
    }

    private fun answerPicked(uri: Uri) {
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun answerCanceled() {
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
    }

    /** Goes from the open growth form, or the photo step of a new plant, through the photo sheet to the system picker, which answers at once. */
    private fun pickPhoto() {
        compose.tap("pick-photo")
        compose.tap("photo-gallery")
        compose.awaitGone("photo-sheet")
    }

    private fun keptPhotoFiles(): List<File> = File(context.filesDir, "growth-photos").listFiles()?.toList().orEmpty()

    private fun stagedPhotoFiles(): List<File> = File(context.cacheDir, "growth-photo-staging").listFiles()?.toList().orEmpty()

    @Test
    fun growthPhotoPickSurvivesCancelDenialUnreadableItemRecreateAndRestart() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12"))
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitGone("today-item-1")

        compose.openPlant(1)
        compose.node("growth-empty").assertIsDisplayed()
        compose.tap("add-growth")
        compose.awaitDay("growth-date", "1월 12일 화요일, 오늘")
        compose.type("growth-memo", "새 잎 2장")

        // Canceled picker: nothing changes, no message.
        answerCanceled()
        pickPhoto()
        compose.waitUntil(5_000) { picker.launches.get() == 1 }
        compose.waitForIdle()
        compose.node("growth-no-photo").assertIsDisplayed()
        compose.onNodeWithTag("photo-message").assertDoesNotExist()
        compose.node("growth-memo").assertTextEquals("새 잎 2장")

        // Access denied (READ_CONTACTS never granted): message, memo kept, no photo.
        answerPicked(Uri.parse("content://com.android.contacts/contacts/1/photo"))
        pickPhoto()
        compose.awaitText("photo-message", MESSAGE_PHOTO_DENIED)
        compose.node("growth-no-photo").assertIsDisplayed()
        compose.node("growth-memo").assertTextEquals("새 잎 2장")

        // Picked item gone before it could be read.
        val gone = insertImage()
        context.contentResolver.delete(gone, null, null)
        insertedImages.remove(gone)
        answerPicked(gone)
        pickPhoto()
        compose.awaitText("photo-message", MESSAGE_PHOTO_UNREADABLE)
        compose.node("growth-no-photo").assertIsDisplayed()
        compose.node("growth-memo").assertTextEquals("새 잎 2장")

        // A readable photo is copied at once and shown.
        val source = insertImage()
        answerPicked(source)
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.onNodeWithTag("photo-message").assertDoesNotExist()
        assertEquals(4, picker.launches.get())

        // Recreating the activity (rotation, process restore) keeps memo, date and the picked photo.
        scenario!!.recreate()
        compose.node("growth-memo").assertTextEquals("새 잎 2장")
        compose.awaitDay("growth-date", "1월 12일 화요일, 오늘")
        compose.awaitTag("form-photo")

        compose.tap("save")
        compose.awaitText("growth-0", "새 잎 2장")
        compose.node("growth-0").assertTextContains("1월 12일 · 사진 1장").assertTextContains("새 잎 2장")
        compose.awaitTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)

        // The original disappears and the app restarts: the copy, the memo and watering remain.
        context.contentResolver.delete(source, null, null)
        insertedImages.remove(source)
        restart()
        compose.openPlant(1)
        compose.node("growth-0").assertTextContains("1월 12일 · 사진 1장").assertTextContains("새 잎 2장")
        compose.awaitTag("growth-photo-0")
        compose.openHistory()
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 15일 (금)")
        compose.tap("back")
        compose.node("detail-next-due").assertTextEquals("다음 물주기 1월 15일 · 3일 뒤")

        // The copy itself is lost: the record and watering stay, the photo says it cannot be opened.
        keptPhotoFiles().forEach { it.delete() }
        restart()
        compose.openPlant(1)
        compose.awaitTag("growth-photo-0-missing")
        compose.node("growth-0").assertTextContains("새 잎 2장").assertTextContains(MESSAGE_PHOTO_MISSING)
        compose.openHistory()
        compose.node("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 15일 (금)")
    }

    /** Picks [bytes] on the open form and waits until the form has its copy. */
    private fun attach(bytes: ByteArray) {
        answerPicked(insertImage(bytes))
        pickPhoto()
        compose.waitUntil("the copy of the picked photo", 10_000) { stagedPhotoFiles().singleOrNull()?.readBytes().contentEquals(bytes) }
        compose.awaitText("pick-photo", "사진 바꾸기")
        compose.awaitTag("form-photo")
    }

    /** Comes back from the picker in every way that attaches no photo. Each time the form says [why] and [asBefore] holds. */
    private fun pickWithoutSuccess(why: (PhotoPick) -> String?, asBefore: () -> Unit) {
        val cutOff = picture(android.graphics.Color.RED, Bitmap.CompressFormat.JPEG).let { it.copyOf(it.size * 9 / 10) }
        val ways = listOf(
            null to null, // canceled
            PhotoPick.Denied to Uri.parse("content://com.android.contacts/contacts/1/photo"),
            PhotoPick.TooLarge to insertImage(ByteArray(MAX_GROWTH_PHOTO_BYTES.toInt() + 1)),
            PhotoPick.Unreadable to insertImage("not an image".toByteArray()),
            PhotoPick.Unreadable to insertImage(cutOff),
        )
        for ((refusal, uri) in ways) {
            if (uri == null) answerCanceled() else answerPicked(uri)
            val launches = picker.launches.get()
            pickPhoto()
            compose.waitUntil("the picker's answer", 5_000) { picker.launches.get() == launches + 1 }
            if (refusal == null) compose.waitForIdle() else compose.awaitText("photo-message", why(refusal)!!)
            compose.waitUntil("the copying to end", 20_000) { compose.textsOf("pick-photo").none { it == "가져오는 중" } }
            if (refusal == null) compose.onNodeWithTag("photo-message").assertDoesNotExist()
            asBefore()
        }
    }

    @Test
    fun aSavedPhotoStaysWhenItsReplacementCannotBeUsedAndGoesWhenItCan() {
        val green = picture(android.graphics.Color.GREEN)
        launch()
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.tap("add-growth")
        compose.type("growth-memo", "새 잎")
        attach(green)
        compose.tap("save")
        compose.awaitTag("growth-photo-0")
        val saved = keptPhotoFiles().single()

        fun assertSavedPhoto() {
            assertEquals(listOf(saved), keptPhotoFiles())
            assertArrayEquals(green, saved.readBytes())
            assertEquals(1, rowsIn("growth_photos WHERE id = '${saved.name}'"))
            assertEquals(emptyList<File>(), stagedPhotoFiles())
        }
        compose.tap("growth-0")
        compose.type("growth-memo", "새 잎 2장")
        pickWithoutSuccess(::pickMessage) {
            compose.awaitTag("form-photo")
            compose.node("growth-memo").assertTextEquals("새 잎 2장")
            assertSavedPhoto()
        }
        compose.tap("save")
        compose.awaitText("growth-0", "새 잎 2장")
        compose.awaitTag("growth-photo-0")
        assertSavedPhoto()

        val blue = picture(android.graphics.Color.BLUE)
        compose.tap("growth-0")
        attach(blue)
        compose.tap("save")
        compose.awaitTag("growth-photo-0")
        assertArrayEquals(blue, keptPhotoFiles().single().readBytes())
        assertEquals(listOf(1, 0), listOf(rowsIn("growth_photos"), rowsIn("growth_photos WHERE id = '${saved.name}'")))
    }

    @Test
    fun theFirstPhotoOfANewPlantStaysWhenItsReplacementCannotBeUsed() {
        val green = picture(android.graphics.Color.GREEN)
        launch()
        compose.startPlant("몬스테라")
        for (step in 2..3) compose.goToStep(step)
        attach(green)
        val picked = stagedPhotoFiles().single()
        pickWithoutSuccess(::firstPhotoMessage) {
            compose.awaitTag("form-photo")
            assertEquals(listOf(picked), stagedPhotoFiles())
        }
        compose.goToStep(4)
        compose.tap("save-without-schedule")
        compose.awaitTag("growth-photo-0")
        assertEquals(picked.name, keptPhotoFiles().single().name)
        assertArrayEquals(green, keptPhotoFiles().single().readBytes())
    }

    @Test
    fun aFormWithoutAPhotoStaysWithoutOneAfterAPickThatCannotBeUsed() {
        launch()
        compose.startPlant("몬스테라")
        for (step in 2..3) compose.goToStep(step)
        pickWithoutSuccess(::firstPhotoMessage) {
            compose.awaitText("pick-photo", "사진 고르기")
            assertEquals(emptyList<File>(), stagedPhotoFiles())
        }
        compose.goToStep(4)
        compose.tap("save-without-schedule")
        compose.node("growth-empty").assertIsDisplayed()

        compose.tap("add-growth")
        compose.type("growth-memo", "새 잎")
        pickWithoutSuccess(::pickMessage) {
            compose.awaitTag("growth-no-photo")
            compose.node("growth-memo").assertTextEquals("새 잎")
            assertEquals(emptyList<File>(), stagedPhotoFiles())
        }
        compose.tap("save")
        compose.awaitText("growth-0", "새 잎")
        assertEquals(listOf(1, 0), listOf(rowsIn("growth_records"), rowsIn("growth_photos")))
        assertEquals(emptyList<File>(), keptPhotoFiles())
    }

    @Test
    fun aPhotoThatCannotBeReadIsToldInSightOnASmallScreen() = onSmallScreen {
        launch()
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.tap("add-growth")
        compose.tap("save")
        compose.awaitAboveKeyboard(scenario!!, "growth-memo", "growth-memo-error", "save")

        val gone = insertImage()
        context.contentResolver.delete(gone, null, null)
        insertedImages.remove(gone)
        answerPicked(gone)
        pickPhoto()
        compose.awaitText("photo-message", MESSAGE_PHOTO_UNREADABLE)
        compose.onNodeWithTag("growth-memo").assertIsNotFocused() // or its keyboard would push the answer out of sight
        compose.awaitWhole("photo-message")

        compose.type("growth-memo", "새 잎")
        compose.awaitGone("growth-memo-error")
        compose.tap("save")
        compose.awaitText("growth-0", "새 잎")
    }

    @Test
    fun growthRecordsAreValidatedEditedAndKeptPerPlant() {
        launch()
        compose.addPlant("몬스테라")
        compose.addPlant("스투키")

        compose.openPlant(1)
        compose.tap("add-growth")
        compose.type("growth-memo", "   ")
        compose.tap("save")
        compose.node("growth-memo-error").assertTextEquals(ERROR_GROWTH_EMPTY)
        compose.type("growth-memo", "물 300ml")
        compose.tap("growth-date")
        compose.node("day-${day("2027-01-13")}").assertHasNoClickAction()
        compose.tap("day-${day("2027-01-10")}")
        compose.tap("calendar-apply")
        compose.awaitGone("calendar")
        compose.tap("save")
        compose.awaitText("growth-0", "물 300ml")
        compose.node("growth-0").assertTextEquals("1월 10일", "물 300ml")

        // The other plant has none of it.
        compose.openPlant(2)
        compose.node("growth-empty").assertIsDisplayed()

        // Edit: change the memo and attach a photo.
        compose.openPlant(1)
        compose.tap("growth-0")
        compose.node("growth-memo").assertTextEquals("물 300ml")
        compose.type("growth-memo", "물 300ml, 새 잎")
        answerPicked(insertImage())
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.tap("save")
        compose.awaitText("growth-0", "바뀜")
        compose.node("growth-0").assertTextContains("1월 10일 · 사진 1장 · 바뀜").assertTextContains("물 300ml, 새 잎")
        assertEquals(1, keptPhotoFiles().size)

        // Replace the photo, then leave without saving: the saved photo stays and the unsaved pick is dropped.
        compose.tap("growth-0")
        answerPicked(insertImage())
        pickPhoto()
        compose.waitUntil(5_000) { picker.launches.get() == 2 && stagedPhotoFiles().isNotEmpty() }
        compose.awaitText("pick-photo", "사진 바꾸기") // back does nothing while the copy is being made
        compose.awaitTag("form-photo")
        compose.tap("back")
        compose.tap("leave-discard")
        compose.awaitTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)
        assertEquals(emptyList<File>(), stagedPhotoFiles())

        // Remove the photo: the memo stays and the copy is deleted.
        compose.tap("growth-0")
        compose.tap("remove-photo")
        compose.tap("confirm-remove-photo")
        compose.node("growth-no-photo").assertIsDisplayed()
        compose.tap("save")
        compose.node("growth-0").assertTextEquals("1월 10일 · 바뀜", "물 300ml, 새 잎")
        compose.awaitGone("growth-photo-0")
        assertEquals(emptyList<File>(), keptPhotoFiles())

        restart()
        compose.openPlant(1)
        compose.node("growth-0").assertTextEquals("1월 10일 · 바뀜", "물 300ml, 새 잎")
        compose.openPlant(2)
        compose.node("growth-empty").assertIsDisplayed()
    }

    @Test
    fun deletingAPlantAsksFirstAndTakesItsScheduleHistoryRecordsAndPhotosAway() {
        launch()
        compose.addPlant("몬스테라", "거실")
        compose.addPlant("스투키")
        compose.setWatering(1, 7, day("2027-01-12"))
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitTag("today-empty")
        compose.openPlant(1)
        compose.tap("add-growth")
        compose.type("growth-memo", "새 잎")
        answerPicked(insertImage())
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.tap("save")
        compose.awaitTag("growth-photo-0")
        assertEquals(1, keptPhotoFiles().size)

        // The question names the plant and what goes with it; 식물 남기기 keeps everything.
        compose.tapInPlantMenu("delete-plant")
        compose.node("delete-plant-title").assertTextEquals(plantDeleteQuestion("몬스테라"))
        compose.node("delete-plant-question").assertTextEquals(PLANT_DELETE_LOSS_HERE)
        compose.tap("dismiss-delete-plant")
        compose.openHistory()
        compose.awaitTag("history-0")
        compose.tap("back")
        compose.awaitTag("growth-0")

        compose.tapInPlantMenu("delete-plant")
        compose.tap("confirm-delete-plant")
        compose.awaitTag("plant-item-2")
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        assertEquals(emptyList<File>(), keptPhotoFiles())

        // Gone after a restart too, and the other plant keeps nothing of it.
        restart()
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plant-item-2")
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        compose.openPlant(2)
        compose.node("growth-empty").assertIsDisplayed()
        compose.openHistory()
        compose.node("history-empty").assertIsDisplayed()
    }

    // --- Adding a plant in four steps, and the schedule sheet -----------------------------------

    @Test
    fun aPlantAddedWithAKnownPlaceAPhotoAndAScheduleOpensWithAllOfThem() {
        launch()
        compose.addPlant("스투키", "거실")
        compose.startPlant("몬스테라")
        compose.goToStep(2)
        compose.node("place-0").assertTextEquals("거실")
        compose.tap("place-0")
        compose.goToStep(3)
        answerPicked(insertImage())
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.goToStep(4)
        compose.pickInterval(7)
        compose.pickDay("schedule-next-day", day("2027-01-14"))
        compose.tap("save")

        fun assertAllOfIt() {
            compose.node("detail-name").assertTextEquals("몬스테라")
            compose.node("detail-location").assertTextEquals("거실")
            assertWatering("7일마다", "다음 물주기 1월 14일 · 2일 뒤")
            compose.awaitTag("growth-photo-0")
            compose.node("growth-0").assertTextEquals("1월 12일 · 사진 1장")
            compose.onNodeWithTag("growth-1").assertDoesNotExist()
        }
        compose.node("detail-name").assertTextEquals("몬스테라")
        compose.node("snackbar").assertTextEquals(MESSAGE_PLANT_ADDED)
        assertAllOfIt()
        assertEquals(1, keptPhotoFiles().size)
        scenario!!.recreate()
        assertAllOfIt()

        compose.tap("back")
        compose.awaitTag("plant-item-2")
    }

    @Test
    fun theThreePlacesChosenLastAreOfferedAndAChangedPlaceComesFirst() {
        launch()
        for ((name, place) in listOf("몬스테라" to "거실", "스투키" to "침실", "고무나무" to "베란다", "칼라데아" to "서재")) compose.addPlant(name, place)

        fun assertOffered(vararg places: String) {
            compose.awaitTag("place-0")
            assertEquals(places.toList(), (0..3).flatMap { compose.textsOf("place-$it") })
        }
        fun assertOfferedToANewPlant(vararg places: String) {
            compose.startPlant("필로덴드론")
            compose.goToStep(2)
            assertOffered(*places)
        }
        assertOfferedToANewPlant("서재", "베란다", "침실")
        compose.tap("back")
        compose.awaitTag("step-1")
        compose.tap("back")
        compose.tap("leave-discard")

        // The first plant moves: its new place is the latest, its old one is gone.
        compose.openPlant(1)
        compose.tapInPlantMenu("edit-plant")
        assertOffered("서재", "베란다", "침실")
        compose.type("plant-location", "욕실")
        compose.tap("save")
        compose.awaitText("detail-location", "욕실")
        assertOfferedToANewPlant("욕실", "서재", "베란다")

        restart()
        assertOfferedToANewPlant("욕실", "서재", "베란다")
    }

    @Test
    fun aPlantIsAddedEvenWhenItsPhotoCannotBeStored() {
        launch()
        compose.startPlant("몬스테라")
        compose.goToStep(2)
        compose.goToStep(3)
        answerPicked(insertImage())
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.goToStep(4)
        whileWritesFail("growth_records") {
            compose.tap("save-without-schedule")
            compose.awaitText("snackbar", MESSAGE_PLANT_ADDED_WITHOUT_PHOTO)
        }
        compose.node("detail-name").assertTextEquals("몬스테라")
        compose.node("growth-empty").assertIsDisplayed()
        assertEquals(listOf(1, 0), listOf(rowsIn("plants"), rowsIn("growth_records")))
        assertEquals(emptyList<File>(), keptPhotoFiles() + stagedPhotoFiles())
    }

    @Test
    fun aFailedSaveStoresNeitherThePlantNorItsScheduleAndTheNextOneStoresBothOnce() {
        launch()
        compose.startPlant("몬스테라")
        for (step in 2..4) compose.goToStep(step)
        compose.pickInterval(7)
        compose.pickDay("schedule-next-day", day("2027-01-14"))
        whileWritesFail("watering_schedules") {
            compose.tap("save")
            compose.node("save-error").assertTextEquals(MESSAGE_SAVE_FAILED)
        }
        assertEquals(listOf(0, 0), listOf(rowsIn("plants"), rowsIn("watering_schedules")))

        compose.tap("save")
        compose.node("detail-name").assertTextEquals("몬스테라")
        assertWatering("7일마다", "다음 물주기 1월 14일 · 2일 뒤")
        assertEquals(listOf(1, 1), listOf(rowsIn("plants"), rowsIn("watering_schedules")))
    }

    @Test
    fun theStepsOfANewPlantKeepEveryInputOnTheWayBackAndAcrossARecreation() {
        launch()
        compose.startPlant("몬스테라")
        compose.goToStep(2)
        compose.type("plant-location", "베란다")
        compose.goToStep(3)
        answerPicked(insertImage())
        pickPhoto()
        compose.awaitTag("form-photo")
        compose.goToStep(4)
        compose.pickInterval(7)
        compose.pickDay("schedule-next-day", day("2027-01-14"))

        fun assertScheduleKept() {
            compose.awaitTag("step-4")
            compose.node("interval-7").assertIsSelected()
            compose.awaitDay("schedule-next-day", "1월 14일 목요일, 2일 뒤")
        }
        scenario!!.recreate()
        assertScheduleKept()

        compose.systemBack()
        compose.awaitTag("step-3")
        compose.awaitTag("form-photo")
        compose.tap("back")
        compose.awaitTag("step-2")
        compose.node("plant-location").assertTextEquals("베란다")
        compose.tap("back")
        compose.awaitTag("step-1")
        compose.node("plant-name").assertTextEquals("몬스테라")

        // Only the way out of the form asks.
        compose.tap("back")
        compose.awaitTag("leave-question")
        compose.tap("leave-stay")
        compose.awaitGone("leave-question")
        for (step in 2..4) compose.goToStep(step)
        assertScheduleKept()
    }

    @Test
    fun anErrorUnderANameOrAMemoStaysUntilTheValueIsRight() {
        fun assertStaysUntilRight(field: String, error: String, right: String) {
            compose.node("$field-error").assertTextEquals(error)
            compose.onNodeWithTag(field).performTextInput(" ")
            compose.node("$field-error").assertTextEquals(error)
            compose.type(field, right)
            compose.awaitGone("$field-error")
        }
        launch()
        compose.openTab(Tab.PLANTS)
        compose.tap("add-plant")
        compose.tap("next")
        assertStaysUntilRight("plant-name", ERROR_BLANK_NAME, "몬스테라")
        for (step in 2..4) compose.goToStep(step)
        compose.tap("save-without-schedule")
        compose.awaitText("detail-name", "몬스테라")

        compose.tapInPlantMenu("edit-plant")
        compose.node("plant-name").performTextClearance()
        compose.tap("save")
        assertStaysUntilRight("plant-name", ERROR_BLANK_NAME, "스투키")
        compose.tap("save")
        compose.awaitText("detail-name", "스투키")

        compose.tap("add-growth")
        compose.tap("save")
        assertStaysUntilRight("growth-memo", ERROR_GROWTH_EMPTY, "새 잎")
        compose.tap("save")
        compose.awaitText("growth-0", "새 잎")
    }

    @Test
    fun aChangedScheduleSheetAsksBeforeBackClosesIt() {
        launch()
        compose.addPlant("몬스테라")
        compose.setWatering(1, 3, day("2027-01-12"))
        compose.tap("edit-schedule")
        compose.pickInterval(7)
        compose.systemBack()
        compose.awaitTag("leave-question")
        compose.tap("leave-stay")
        compose.awaitGone("leave-question")
        compose.node("interval-7").assertIsSelected()

        compose.systemBack()
        compose.tap("leave-discard")
        compose.awaitGone("schedule")
        assertWatering("3일마다", "오늘 물주기")
        compose.tap("edit-schedule") // reads the stored schedule again
        compose.node("interval-3").assertIsSelected()
        compose.awaitDay("schedule-next-day", "1월 12일 화요일, 오늘")
    }

    /** ScreenScaffold in design/Layout.kt: one distance between the cards and sections of every screen. */
    @Test
    fun theCardsAndSectionsOfAScreenAreSixteenDpApart() {
        launch()
        compose.addPlant("몬스테라", "거실")
        compose.addPlant("스투키")
        compose.addPlant("고무나무")
        assertEquals(16f, dpBetween(compose.node("plant-item-1"), compose.node("plant-item-3")), 1f) // two cards to a row

        compose.openPlant(1)
        for (memo in listOf("새 잎", "꽃")) {
            compose.tap("add-growth")
            compose.type("growth-memo", memo)
            compose.tap("save")
            compose.awaitTag("detail-name")
        }
        assertEquals(16f, dpBetween(compose.node("growth-0"), compose.node("growth-1")), 1f)
        assertEquals(16f, dpBetween(compose.node("next-care"), compose.node("edit-schedule")), 1f)
        assertEquals(16f, dpBetween(compose.node("open-suggestions"), compose.node("open-history")), 1f) // the section starts with its button

        // A message lies over the list and takes no room: the summary stays right under the day.
        for (id in 1L..2L) compose.setWatering(id, 7, day("2027-01-12"))
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitText("snackbar", "물주기 완료")
        compose.awaitGone("today-item-1")
        compose.waitForIdle()
        assertEquals(16f, dpBetween(compose.node("today-date"), compose.node("today-summary")), 1f)
        assertEquals(16f + 16f, dpBetween(compose.node("today-summary"), compose.node("today-item-2")), 1f) // the card's own padding
    }

    /** Lead in design/Layout.kt: the quiet line belongs to the title above it. */
    @Test
    fun theSupportingLineOfALeadStartsFourDpUnderItsTitle() {
        launch()
        compose.addPlant("몬스테라", "거실")
        compose.openPlant(1)
        assertEquals(4f, dpBetween(compose.node("detail-name"), compose.node("detail-location")), 1f)
    }

    private fun section(title: String) = compose.onNode(isHeading() and hasText(title))

    /** Places before clipping, since the lower element may still be under the screen's lower edge. */
    private fun dpBetween(elementAbove: SemanticsNodeInteraction, elementBelow: SemanticsNodeInteraction): Float {
        val above = elementAbove.fetchSemanticsNode()
        val below = elementBelow.fetchSemanticsNode()
        return (below.positionInRoot.y - above.positionInRoot.y - above.size.height) / context.resources.displayMetrics.density
    }

    /** AppBar in design/Layout.kt: a 48dp button that is only an arrow, so its description is all a screen reader gets. */
    @Test
    fun theWayBackIsAnArrowPointingLeftInA48DpButton() {
        launch()
        compose.addPlant("몬스테라", "거실")
        compose.openPlant(1)
        val back = compose.node("back").assertContentDescriptionEquals("뒤로").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        val shot = back.captureToImage().asAndroidBitmap()
        val density = context.resources.displayMetrics.density
        val paper = shot.getPixel(0, 0) shr 16 and 0xFF

        /** Whether something is drawn within 1dp of the point [x] dp from the left edge and [y] dp under the middle. */
        fun drawn(x: Int, y: Int): Boolean {
            val reach = density.toInt()
            val centerX = (x * density).toInt()
            val centerY = shot.height / 2 + (y * density).toInt()
            return (centerX - reach..centerX + reach).any { px ->
                (centerY - reach..centerY + reach).any { py -> kotlin.math.abs((shot.getPixel(px, py) shr 16 and 0xFF) - paper) > 64 }
            }
        }
        // The 24dp icon is centered: its point is at 16dp, its shaft ends at 32dp, and its head is 4dp up and down at 20dp.
        assertEquals(
            "upper and lower half of the head, shaft, then the two places the head of an arrow pointing right would use",
            listOf(true, true, true, false, false),
            listOf(drawn(20, -4), drawn(20, 4), drawn(28, 0), drawn(28, -4), drawn(28, 4)),
        )

        compose.tap("back")
        compose.awaitTag("plant-item-1")
    }
}
