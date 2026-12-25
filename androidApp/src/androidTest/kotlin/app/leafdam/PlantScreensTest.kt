package app.leafdam

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.CloseResult
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.ui.PLANT_DELETE_LOSS
import app.leafdam.ui.plantDeleteQuestion
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Every record row the history test stores. */
private val HISTORY_ROWS = listOf("history-0", "history-1", "care-history-0", "growth-0", "growth-1")

/**
 * The plant list, the plant's detail, 전체 기록 and the full screen photo through the real activity
 * and Room file. Dates as in [MainActivityTest]: 2027-01-12 08:00 in Seoul.
 */
class PlantScreensTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val seoul = TimeZone.of("Asia/Seoul")
    private val now = ms("2027-01-11T23:00:00Z")
    private val database get() = LeafdamEnvironment.database(context)
    private var scenario: ActivityScenario<MainActivity>? = null

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()

    private fun day(iso: String) = LocalDate.parse(iso).toEpochDays()

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.clock = AppClock({ now }, { seoul })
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
        File(context.filesDir, "growth-photos").deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun storePlant(name: String): Long = runBlocking { PlantRepository(database).add(name).id }

    private fun storeGrowth(plantId: Long, id: String, epochDay: Long, memo: String, photo: GrowthPhoto? = null) = runBlocking {
        assertTrue(GrowthRepository(database).save(id, plantId, epochDay, memo, photo, now) is GrowthSaveResult.Saved)
    }

    /** A real one-color PNG kept as photo [id], as a saved pick is. */
    private fun storePhoto(id: String, color: Int): GrowthPhoto = runBlocking {
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        assertTrue(AndroidGrowthPhotos(context).store(id, png))
        GrowthPhoto(id, "content://media/external/images/media/1", "image/png", png.size.toLong(), now)
    }

    private fun top(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y

    /** Walks down the page: each of [rows] stands above the one after it. */
    private fun assertDownThePage(vararg rows: String) {
        for ((above, below) in rows.toList().zipWithNext()) {
            compose.node(above)
            compose.node(below)
            assertTrue("$above is above $below", top(above) < top(below))
        }
    }

    /** Only with one kind picked: its few rows are all on screen, so a row that is not there is not on the page. */
    private fun assertOnlyRows(vararg shown: String) {
        shown.forEach { compose.awaitTag(it) }
        (HISTORY_ROWS - shown.toSet()).forEach { compose.onNodeWithTag(it, useUnmergedTree = true).assertDoesNotExist() }
    }

    /** The full screen photo read as [description]. */
    private fun fullPhoto(description: String): SemanticsNodeInteraction {
        val photo = hasTestTag("full-photo") and hasContentDescription(description)
        compose.waitUntil("the photo '$description'", 20_000) { compose.onAllNodes(photo).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(photo)
    }

    /** The system's back goes to the window with the focus, which an open menu takes a moment after it shows. */
    private fun backOutOfTheMenu() {
        compose.waitUntil("the menu taking the focus", 10_000) {
            var activityFocused = true
            scenario!!.onActivity { activityFocused = it.hasWindowFocus() }
            !activityFocused
        }
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    @Test
    fun everyKindOfRecordIsOnTheHistoryByDayAndTheChipsPickOneKind() {
        val plant = storePlant("몬스테라")
        runBlocking {
            WateringScheduleRepository(database).save(WateringSchedule(plant, 2, day("2027-01-08")))
            val watering = WateringRepository(database)
            for ((id, date) in listOf("w-1" to "2027-01-08", "w-2" to "2027-01-10")) {
                assertTrue(watering.close(plant, day(date), WateringEventKind.COMPLETED, id, ms("${date}T01:00:00Z"), seoul) is CloseResult.Closed)
            }
            val care = CareRepository(database)
            care.saveSchedule(CareSchedule(plant, CareType.FERTILIZING, 30, day("2027-01-09")))
            val fed = care.complete(plant, CareType.FERTILIZING, day("2027-01-09"), "c-1", ms("2027-01-09T01:00:00Z"), seoul)
            assertTrue(fed is CareCloseResult.Closed)
        }
        storeGrowth(plant, "g-2", day("2027-01-11"), "새 잎")
        storeGrowth(plant, "g-1", day("2027-01-07"), "첫 잎")
        launch()
        compose.openPlant(plant)
        compose.openHistory()

        assertDownThePage("growth-0", "history-0", "care-history-0", "history-1", "growth-1")
        compose.node("history-0").assertTextEquals("1월 10일 (일)", "물 줌", "다음 물주기는 1월 12일 (화)")
        compose.node("care-history-0").assertTextEquals("1월 9일 (토)", "비료 줌", "다음 비료는 2월 8일 (월)")
        compose.node("history-1").assertTextEquals("1월 8일 (금)", "물 줌")

        compose.tap("history-kind-fertilizing")
        assertOnlyRows("care-history-0")
        compose.tap("history-kind-growth")
        assertOnlyRows("growth-0", "growth-1")
        compose.tap("history-kind-repotting")
        compose.awaitTag("history-none-of-kind")
        assertOnlyRows()
        compose.tap("history-kind-watering")
        assertOnlyRows("history-0", "history-1")

        scenario!!.recreate()
        assertOnlyRows("history-0", "history-1")
        compose.node("history-kind-watering").assertIsSelected()
        compose.node("history-title").assertIsDisplayed()
    }

    @Test
    fun aRecordOlderThanThePreviewIsReachedFromTheDetail() {
        val plant = storePlant("몬스테라")
        repeat(5) { storeGrowth(plant, "g-$it", day("2027-01-12") - it, "성장 $it") }
        launch()
        compose.openPlant(plant)
        compose.awaitTag("growth-2")
        compose.onNodeWithTag("growth-3", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("growth-4", useUnmergedTree = true).assertDoesNotExist()

        compose.tap("open-growth-history")
        compose.awaitTag("history-title")
        compose.node("history-kind-growth").assertIsSelected()
        compose.node("growth-4").assertTextContains("성장 4")
        compose.tap("growth-4")
        compose.node("growth-memo").assertTextEquals("성장 4")
    }

    @Test
    fun aPhotoOpensFullScreenAndTheNeighbouringPhotosAreASwipeAway() {
        val plant = storePlant("몬스테라")
        storeGrowth(plant, "g-new", day("2027-01-12"), "새 잎", storePhoto("p-new", Color.GREEN))
        storeGrowth(plant, "g-old", day("2027-01-10"), "첫 잎", storePhoto("p-old", Color.YELLOW))
        launch()
        compose.openPlant(plant)

        compose.tap("growth-photo-0")
        fullPhoto("1월 12일 몬스테라 성장 사진").assertIsDisplayed()
        compose.node("photo-place").assertTextEquals("1 / 2")
        fullPhoto("1월 12일 몬스테라 성장 사진").performTouchInput { swipeLeft() }
        compose.awaitText("photo-place", "2 / 2")
        fullPhoto("1월 10일 몬스테라 성장 사진").assertIsDisplayed()

        compose.tap("edit-growth")
        compose.node("growth-memo").assertTextEquals("첫 잎")
        compose.tap("back")
        compose.awaitText("photo-place", "2 / 2")
        compose.tap("back")
        compose.awaitTag("detail-name")
        compose.awaitGone("full-photo")
    }

    @Test
    fun aPhotoUpCloseMovesUnderTheFingerAndTheNextOneWaitsUntilItIsWholeAgain() {
        val plant = storePlant("몬스테라")
        storeGrowth(plant, "g-new", day("2027-01-12"), "새 잎", storePhoto("p-new", Color.GREEN))
        storeGrowth(plant, "g-old", day("2027-01-10"), "첫 잎", storePhoto("p-old", Color.YELLOW))
        launch()
        compose.openPlant(plant)
        compose.tap("growth-photo-0")
        val photo = fullPhoto("1월 12일 몬스테라 성장 사진")

        photo.performTouchInput {
            pinch(center - Offset(0f, 100f), center - Offset(0f, 400f), center + Offset(0f, 100f), center + Offset(0f, 400f))
        }
        photo.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.node("photo-place").assertTextEquals("1 / 2")

        photo.performTouchInput { doubleClick() }
        photo.performTouchInput { swipeLeft() }
        compose.awaitText("photo-place", "2 / 2")
    }

    @Test
    fun aPhotoWhoseDayIsChangedStaysTheOneShown() {
        val plant = storePlant("몬스테라")
        storeGrowth(plant, "g-new", day("2027-01-12"), "새 잎", storePhoto("p-new", Color.GREEN))
        storeGrowth(plant, "g-old", day("2027-01-10"), "첫 잎", storePhoto("p-old", Color.YELLOW))
        launch()
        compose.openPlant(plant)
        compose.tap("growth-photo-0")
        fullPhoto("1월 12일 몬스테라 성장 사진").assertIsDisplayed()

        val photo = GrowthPhoto("p-new", "content://media/external/images/media/1", "image/png", 1, now)
        storeGrowth(plant, "g-new", day("2027-01-09"), "새 잎", photo)
        scenario!!.recreate()
        fullPhoto("1월 9일 몬스테라 성장 사진").assertIsDisplayed()
        compose.awaitText("photo-place", "2 / 2")
    }

    @Test
    fun aPhotoTakenOutInTheFormLeadsBackToTheDetail() {
        val plant = storePlant("몬스테라")
        storeGrowth(plant, "g-1", day("2027-01-12"), "새 잎", storePhoto("p-1", Color.GREEN))
        launch()
        compose.openPlant(plant)
        compose.tap("growth-photo-0")
        fullPhoto("1월 12일 몬스테라 성장 사진").assertIsDisplayed()

        val stored = runBlocking { GrowthRepository(database).recordsFor(plant).single() }
        storeGrowth(plant, stored.id, stored.epochDay, stored.memo)
        scenario!!.recreate()
        compose.awaitTag("detail-name")
        compose.node("growth-0").assertTextEquals("1월 12일 · 바뀜", "새 잎")
    }

    @Test
    fun aPhotoWhoseFileIsGoneKeepsItsRecordAndSaysSo() {
        val plant = storePlant("몬스테라")
        storeGrowth(plant, "g-1", day("2027-01-12"), "새 잎", storePhoto("p-1", Color.GREEN))
        assertTrue(File(context.filesDir, "growth-photos/p-1").delete())
        launch()
        compose.openPlant(plant)

        compose.node("growth-photo-0-missing").assertTextEquals("사진을 열 수 없어요. 기록은 그대로예요.")
        compose.node("growth-0").assertTextContains("새 잎")
        compose.onNodeWithTag("growth-photo-0", useUnmergedTree = true).assertDoesNotExist()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-$plant").assertTextContains("몬스테라")
    }

    @Test
    fun theMenuHoldsEditHistoryAndDelete() {
        val plant = storePlant("몬스테라")
        launch()
        compose.openPlant(plant)

        compose.tap("plant-menu")
        compose.awaitTag("edit-plant")
        backOutOfTheMenu()
        compose.awaitGone("edit-plant")
        compose.node("detail-name").assertTextEquals("몬스테라")

        compose.tapInPlantMenu("edit-plant")
        compose.awaitTag("plant-name")
        assertEquals(listOf("몬스테라"), compose.textsOf("plant-name"))
        compose.tap("back")

        compose.tapInPlantMenu("menu-history")
        compose.awaitTag("history-empty")
        compose.tap("back")

        compose.tapInPlantMenu("delete-plant")
        compose.node("delete-plant-title").assertTextEquals(plantDeleteQuestion("몬스테라"))
        compose.node("delete-plant-question").assertTextEquals(PLANT_DELETE_LOSS)
        compose.tap("dismiss-delete-plant")
        compose.awaitGone("delete-plant-question")
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-$plant").assertTextContains("몬스테라")
    }

    @Test
    fun aDoubleTapOnAPlantOpensItOnce() {
        val plant = storePlant("몬스테라")
        launch()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-$plant").performTouchInput {
            click()
            click()
        }
        compose.awaitTag("detail-name")

        compose.tap("back")
        compose.awaitTag("plant-item-$plant")
        compose.onNodeWithTag("detail-name").assertDoesNotExist()
    }

    @Test
    fun thirtyPlantsScrollToTheLastOneAndItOpens() {
        repeat(30) { storePlant("식물 ${it + 1}") }
        launch()
        compose.openTab(Tab.PLANTS)
        compose.node("plant-item-30").assertIsDisplayed()
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        compose.tap("plant-item-30")
        compose.node("detail-name").assertTextEquals("식물 30")

        compose.tap("back")
        // Not awaitTag, which would scroll to the card: the list has to be there by itself.
        compose.waitUntil("the list where it was", 20_000) { compose.isShown("plant-item-30") }
        compose.onNodeWithTag("plant-item-30").assertIsDisplayed()
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
    }

    @Test
    fun nextCareSaysWhichCareComesFirst() {
        val plant = storePlant("몬스테라")
        runBlocking {
            WateringScheduleRepository(database).save(WateringSchedule(plant, 7, day("2027-01-15")))
            CareRepository(database).saveSchedule(CareSchedule(plant, CareType.FERTILIZING, 30, day("2027-01-10")))
        }
        launch()
        compose.openPlant(plant)
        compose.node("next-care-headline").assertTextEquals("비료 줄 날이 2일 지났어요")

        compose.tap("next-care-schedule")
        compose.awaitTag("schedule-next-day")
        compose.onNode(isHeading() and hasText("비료 일정 편집")).assertIsDisplayed()
        assertEquals(listOf("1월 10일 (일)", "2일 지남"), compose.textsOf("schedule-next-day"))
    }

    @Test
    fun aPlantDeletedMeanwhileSaysSo() {
        val plant = storePlant("몬스테라")
        val other = storePlant("스투키")
        launch()
        compose.openPlant(plant)

        runBlocking { assertTrue(PlantRepository(database).delete(plant) is PlantDeleteResult.Deleted) }
        scenario!!.recreate()
        compose.node("gone").assertTextEquals("식물을 찾을 수 없어요")
        compose.tap("dismiss")
        compose.awaitTag("plant-item-$other")
        compose.onNodeWithTag("plant-item-$plant").assertDoesNotExist()
    }
}
