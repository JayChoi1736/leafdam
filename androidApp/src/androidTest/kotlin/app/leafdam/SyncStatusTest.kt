package app.leafdam

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.room.useReaderConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncState
import app.leafdam.ui.MESSAGE_PHOTO_UPLOADING
import app.leafdam.ui.syncBadge
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER_A = "11111111-1111-1111-1111-111111111111"
private const val EMAIL_A = "a@leafdam.test"

/**
 * The real activity, Room file and change queue against a fake account server (docs/sync-push.md):
 * records saved without a connection say "아직 보내지 않았어요" under them, a refused send says
 * "보내지 못했어요", and the lines go away once a new connection sends everything. Airplane mode is
 * simulated by [online] (what the system reports) while the fake server stays reachable, so only
 * the app's own rule keeps requests from going out. Photos have a line of their own, which says
 * "사진 업로드됨" once the server has them (docs/photo-storage.md).
 */
class SyncStatusTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val online = MutableStateFlow(false)
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedOnline = LeafdamEnvironment.online

    /** Every sync_write that reached the fake server: (request_id, table_name, row_data). */
    private val writes = CopyOnWriteArrayList<Triple<String, String, JSONObject>>()

    @Volatile
    private var serverDown = false

    /** Storage's answer to an upload: 413 refuses the photo for good, 503 lets the app try again. */
    @Volatile
    private var uploadAnswer = HttpStatusCode.OK

    /** Holds the answer to an upload back until it completes. */
    @Volatile
    private var uploadGate: CompletableDeferred<Unit>? = null

    /** The server id of every photo whose upload reached the fake server, in order. */
    private val uploads = CopyOnWriteArrayList<String>()

    /** Holds the answer to a sync_write back until it completes; [writesHeld] counts the held ones. */
    @Volatile
    private var writeGate: CompletableDeferred<Unit>? = null

    @Volatile
    private var writesHeld = 0

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /** Password sign-in for a@, and sync_write that applies every request once (a resend gets the same answer). */
    private val fakeServer = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        when {
            request.url.encodedPath.endsWith("/token") -> respond(
                """{"access_token":"${jwt(USER_A)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-a",""" +
                    """"user":{"id":"$USER_A","aud":"authenticated","role":"authenticated","email":"$EMAIL_A"}}""",
                HttpStatusCode.OK,
                json,
            )
            request.url.encodedPath.endsWith("/rpc/sync_write") -> {
                writeGate?.let {
                    writesHeld++
                    it.await()
                }
                if (serverDown) {
                    respond("""{"message":"unavailable"}""", HttpStatusCode.ServiceUnavailable, json)
                } else {
                    val call = JSONObject(body)
                    val row = call.getJSONObject("row_data")
                    val requestId = call.getString("request_id")
                    if (writes.none { it.first == requestId }) writes += Triple(requestId, call.getString("table_name"), row)
                    val version = writes.count { it.second == call.getString("table_name") && it.third.getString("id") == row.getString("id") }
                    respond("""{"status":"applied","server_version":$version,"row":$row}""", HttpStatusCode.OK, json)
                }
            }
            request.url.encodedPath.endsWith("/rpc/read_own_rows") -> respond(
                """{"plants":[],"watering_schedules":[],"care_events":[],"growth_records":[],"growth_photos":[]}""",
                HttpStatusCode.OK,
                json,
            )
            "/storage/v1/object/growth-photos/" in request.url.encodedPath -> {
                uploads += request.url.encodedPath.substringAfterLast('/')
                uploadGate?.await()
                respond("{}", uploadAnswer, json)
            }
            else -> error("unexpected request ${request.url}")
        }
    }

    @Before
    fun freshInstall() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.online = { online }
        // 2027-01-12 08:00 in Seoul.
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        kotlinx.coroutines.runBlocking { WateringReminders.sync(context) }
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
        LeafdamEnvironment.online = savedOnline
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        File(context.filesDir, "growth-photos").deleteRecursively()
    }

    private fun tables() = writes.map { it.second }

    private fun storePlant(name: String): Long =
        runBlocking { PlantRepository(LeafdamEnvironment.database(context)).add(name).id }

    /** A growth record of [day] with a real picture, saved as the form saves it. */
    private fun storePhoto(plantId: Long, photoId: String, day: String) = runBlocking {
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        assertTrue(AndroidGrowthPhotos(context).store(photoId, png))
        val now = LeafdamEnvironment.clock.nowMillis()
        val photo = GrowthPhoto(photoId, "content://media/external/images/media/1", "image/png", png.size.toLong(), now)
        val saved = GrowthRepository(LeafdamEnvironment.database(context))
            .save("g-$photoId", plantId, LocalDate.parse(day).toEpochDays(), "", photo, now)
        assertTrue(saved is GrowthSaveResult.Saved)
    }

    private fun awaitQueued(photoId: String, state: String) = compose.waitUntil("$photoId $state", 20_000) {
        countRows(context, "SELECT COUNT(*) FROM sync_queue WHERE local_id = '$photoId' AND state = '$state'") == 1
    }

    /** What the server calls photo [photoId]. */
    private fun serverId(photoId: String): String = runBlocking {
        LeafdamEnvironment.database(context).useReaderConnection { connection ->
            connection.usePrepared("SELECT server_id FROM sync_rows WHERE local_id = '$photoId'") {
                it.step()
                it.getText(0)
            }
        }
    }

    /** The photo of card [index] says [text] on its way to the server, and not that it is there. */
    private fun assertOnItsWay(index: Int, text: String) {
        compose.awaitText("photo-sync-$index", text)
        compose.onNodeWithTag("photo-uploaded-$index", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun assertUploaded(index: Int) {
        compose.node("photo-uploaded-$index")
        assertEquals(listOf("사진 업로드됨"), compose.textsOf("photo-uploaded-$index"))
        compose.onNodeWithTag("photo-sync-$index", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("retry-photo-$index", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun offlineRecordsSayWaitingAFailedSendSaysFailedAndANewConnectionSendsThemOnce() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(EMAIL_A, "local-only-pw", USER_A)

        // Airplane mode: add a plant, give it a schedule due today, water it and correct that to skipped.
        compose.addPlant("몬스테라")
        compose.awaitText("sync-plant-1", syncBadge(SyncState.WAITING))
        compose.setWatering(1, 7, LocalDate.parse("2027-01-12").toEpochDays())
        compose.awaitText("sync-schedule", syncLabel(SyncState.WAITING))
        compose.onNodeWithTag("sync-detail-plant").assertExists()
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitTag("today-empty")
        compose.openPlant(1)
        compose.openHistory()
        compose.awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        compose.tap("edit-event")
        compose.tap("choose-skipped")
        compose.tap("change-event")
        compose.tap("confirm")
        compose.awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        assertEquals("nothing goes out without a connection", emptyList<String>(), tables())

        // The connection is back: everything goes out once and the lines go away.
        online.value = true
        compose.awaitGone("sync-history-0")
        compose.tap("back")
        compose.awaitTag("detail-name")
        compose.awaitGone("sync-schedule")
        compose.awaitGone("sync-detail-plant")
        assertEquals(listOf("plants", "watering_schedules", "care_events"), tables())
        assertEquals("skipped", writes.single { it.second == "care_events" }.third.getString("kind"))

        // The server fails: the change stays on the device and says so.
        serverDown = true
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-name", "몬스테라 큰 화분")
        compose.tap("save")
        compose.awaitText("detail-name", "몬스테라 큰 화분")
        compose.awaitText("sync-detail-plant", syncLabel(SyncState.FAILED))

        // Airplane mode on and off again: the new connection sends it at once, without waiting for the retry time.
        serverDown = false
        online.value = false
        compose.waitForIdle()
        Thread.sleep(1_000) // the app sees the drop before the connection comes back
        online.value = true
        compose.awaitGone("sync-detail-plant")
        assertEquals(listOf("plants", "watering_schedules", "care_events", "plants"), tables())
        assertEquals("몬스테라 큰 화분", writes.last().third.getString("name"))
        assertEquals("the same plant", writes.first().third.getString("id"), writes.last().third.getString("id"))
        compose.tap("back")
        compose.awaitTag("plant-item-1")
        compose.awaitGone("sync-plant-1")
    }

    @Test
    fun aPhotoSaysUploadedOnlyOnceTheServerHasIt() {
        // Without an account the photo is only on this device, and no line speaks of a server.
        val guests = storePlant("스투키")
        storePhoto(guests, "p-guest", "2027-01-11")
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.openPlant(guests)
        compose.node("growth-photo-0")
        compose.onNodeWithTag("photo-sync-0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("photo-uploaded-0", useUnmergedTree = true).assertDoesNotExist()

        // With one: a photo the server took, one it refuses for good and one it could not take now.
        online.value = true
        compose.signInAs(EMAIL_A, "local-only-pw", USER_A)
        val plant = storePlant("몬스테라")
        storePhoto(plant, "p-taken", "2027-01-08")
        compose.waitUntil("p-taken on the server", 20_000) {
            countRows(context, "SELECT COUNT(*) FROM sync_rows WHERE local_id = 'p-taken' AND server_version IS NOT NULL") == 1
        }
        uploadAnswer = HttpStatusCode.PayloadTooLarge
        storePhoto(plant, "p-refused", "2027-01-09")
        awaitQueued("p-refused", "rejected")
        uploadAnswer = HttpStatusCode.ServiceUnavailable
        storePhoto(plant, "p-failed", "2027-01-10")
        awaitQueued("p-failed", "failed")

        compose.openPlant(plant)
        repeat(2) { page ->
            if (page == 1) compose.openHistory()
            compose.node("retry-photo-0")
            assertOnItsWay(0, "사진을 보내지 못했어요. 연결되면 자동으로 다시 보내요.")
            compose.node("change-photo-1") // the same photo would be refused again
            assertFalse(compose.isShown("retry-photo-1"))
            assertOnItsWay(1, "사진이 너무 커서 보낼 수 없어요. 20MB 이하인 사진을 골라 주세요.")
            assertUploaded(2)
        }

        // DT-24 on 전체 기록: asked for again it waits, and says it is up once the server took it.
        online.value = false
        compose.waitForIdle()
        Thread.sleep(1_000) // the app sees the drop before the user asks
        compose.tap("retry-photo-0")
        assertOnItsWay(0, "사진은 이 기기에 저장했어요. 아직 보내지 않았어요.")
        uploadAnswer = HttpStatusCode.OK
        val gate = CompletableDeferred<Unit>().also { uploadGate = it }
        online.value = true
        assertOnItsWay(0, MESSAGE_PHOTO_UPLOADING)
        assertFalse("nothing to ask for while it goes out", compose.isShown("retry-photo-0"))
        gate.complete(Unit)
        assertUploaded(0)
        compose.node("change-photo-1")
        assertOnItsWay(1, "사진이 너무 커서 보낼 수 없어요.")
        compose.tap("back")
        compose.awaitTag("detail-name")
        assertUploaded(0)

        // The way on for the refused one is its record, where another photo can be picked.
        compose.tap("change-photo-1")
        compose.awaitTag("pick-photo")
    }

    @Test
    fun onlyThePhotoOnItsWaySaysSoWhileAnotherWaitsItsTurn() {
        val waiting = "사진은 이 기기에 저장했어요. 아직 보내지 않았어요."
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(EMAIL_A, "local-only-pw", USER_A)
        val plant = storePlant("몬스테라")
        storePhoto(plant, "p-first", "2027-01-09") // card 1
        storePhoto(plant, "p-second", "2027-01-10") // card 0
        compose.openPlant(plant)
        assertOnItsWay(1, waiting)
        assertOnItsWay(0, waiting)

        // The connection is back, and the server holds its answer to the first photo.
        val first = CompletableDeferred<Unit>().also { uploadGate = it }
        online.value = true
        repeat(2) { page ->
            if (page == 1) compose.openHistory()
            assertOnItsWay(1, MESSAGE_PHOTO_UPLOADING)
            compose.waitForIdle()
            assertOnItsWay(0, waiting)
            assertEquals("the second photo is not asked for yet", listOf(serverId("p-first")), uploads.toList())
        }

        // Its turn comes once the first one is there.
        val second = CompletableDeferred<Unit>().also { uploadGate = it }
        first.complete(Unit)
        assertUploaded(1)
        assertOnItsWay(0, MESSAGE_PHOTO_UPLOADING)
        assertEquals(listOf(serverId("p-first"), serverId("p-second")), uploads.toList())
        second.complete(Unit)
        assertUploaded(0)

        // A refused photo is no longer on its way while the words saved meanwhile go out.
        val third = CompletableDeferred<Unit>().also { uploadGate = it }
        uploadAnswer = HttpStatusCode.PayloadTooLarge
        storePhoto(plant, "p-third", "2027-01-11")
        compose.tap("back") // the plant's page reads its records anew
        compose.awaitTag("detail-name")
        assertOnItsWay(0, MESSAGE_PHOTO_UPLOADING)
        val words = CompletableDeferred<Unit>().also { writeGate = it }
        storePlant("스투키")
        third.complete(Unit)
        awaitQueued("p-third", "rejected")
        compose.waitUntil("the new plant on its way", 20_000) { writesHeld == 1 }
        assertOnItsWay(0, "사진이 너무 커서 보낼 수 없어요. 20MB 이하인 사진을 골라 주세요.")
        compose.node("change-photo-0")
        words.complete(Unit)
    }
}
