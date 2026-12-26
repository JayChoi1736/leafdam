package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.ChangeQueue
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.PhotoSyncStatus
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.RecordedDate
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.SyncState
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.photoSyncLabel
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.okhttp.OkHttp
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val NOTHING = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

private const val DAY = 86_400_000L

/**
 * Deletion against change between two devices of one account on the local Supabase
 * (docs/sync-conflicts.md CF-2, CF-3). Device X is the app on the emulator; device Y is a second
 * client inside the test with its own Room file and session. Only the device that syncs later
 * is asked, on the conflict screen; until it picks nothing of either side is lost, and the pick
 * ends the same on X, Y and the server. SYNC-09: Y deletes the plant with its history E1, E2
 * while X records E9 in real airplane mode; "식물 삭제 유지" leaves no trace of P1 or E9 anywhere,
 * "식물 되살리기" brings P1 back with E1, E2, E9 and the same ids. SYNC-07 on the plant: X's
 * offline rename of the deleted plant is part of the same pick. SYNC-08 on the plant: X deletes
 * the plant offline while Y waters it; X is asked from 내 식물. A photo X sends again
 * after deleting its plant offline (its metadata got a 503 before) loses to Y's photo on the note
 * with a real 409 and does not hold the deletion back. Needs server settings in
 * the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class DeleteConflictLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("delete-conflict-e2e-device-y.db")
    private var device: Device? = null
    private val insertedImages = mutableListOf<Uri>()

    /** While true, the app's photo metadata writes (rpc/sync_write of growth_photos) get a 503 and never reach the server. */
    @Volatile
    private var failPhotoWrites = false

    /** The HTTP status of each of the app's photo metadata writes, in order: 503 for the failed ones, else the server's. */
    private val photoWriteStatuses = CopyOnWriteArrayList<Int>()

    private val engine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                val photoWrite = request.url.encodedPath == "/rest/v1/rpc/sync_write" &&
                    Regex("\"table_name\"\\s*:\\s*\"growth_photos\"").containsMatchIn(Buffer().also { request.body?.writeTo(it) }.readUtf8())
                if (photoWrite && failPhotoWrites) {
                    photoWriteStatuses += 503
                    return@Interceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(503).message("Service Unavailable")
                        .body("""{"code":"PGRST000","details":null,"hint":null,"message":"unavailable"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                chain.proceed(request).also { if (photoWrite) photoWriteStatuses += it.code }
            },
        )
    }

    /** Stands in for the system photo picker, as in PhotoLocalSupabaseTest. */
    private class PickerStub : Instrumentation.ActivityMonitor() {
        @Volatile
        var answer: Instrumentation.ActivityResult? = null

        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            val pickerActions = setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)
            if (intent.action !in pickerActions) return null
            return checkNotNull(answer) { "No picker answer set" }
        }
    }

    private val picker = PickerStub()

    private class MemorySecrets : SecretStore {
        private val values = ConcurrentHashMap<String, String>()

        override suspend fun read(name: String): String? = values[name]

        override suspend fun write(name: String, value: String) {
            values[name] = value
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    /** Device Y: its own Room file, photo files, session and change queue. */
    private inner class Device {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, deviceFile.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-delete-conflict-device-y").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }
        val plants = PlantRepository(db)
        val watering = WateringRepository(db)

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        fun close() {
            db.close()
            runBlocking { accounts.close() }
        }
    }

    @Before
    fun freshInstallWithServer() {
        instrumentation.addMonitor(picker) // first: cleanUp removes it, also after a skip
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        airplaneMode(false)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = null
    }

    @After
    fun cleanUp() {
        airplaneMode(false)
        instrumentation.removeMonitor(picker)
        scenario?.close()
        device?.close()
        insertedImages.forEach { context.contentResolver.delete(it, null, null) }
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        context.deleteDatabase(deviceFile.absolutePath)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        File(context.filesDir, "growth-photos").deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).let { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
        }

    /** Real airplane mode on the emulator; waits until the system reports the network gone or back. */
    private fun airplaneMode(on: Boolean) {
        shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val deadline = System.currentTimeMillis() + 60_000
        while ((connectivity.activeNetwork != null) == on && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertEquals("airplane mode ${if (on) "on" else "off"}", !on, connectivity.activeNetwork != null)
    }

    /**
     * Waits for [done] after the app's connection came back. The first request right after the
     * network returns can still fail while routes come up; leaving and coming back to the app
     * starts the next send and read at once, as a user would.
     */
    private fun afterReconnect(done: () -> Boolean) {
        repeat(3) {
            try {
                compose.waitUntil(20_000) { done() }
                return
            } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                scenario!!.moveToState(Lifecycle.State.CREATED)
                scenario!!.moveToState(Lifecycle.State.RESUMED)
            }
        }
        compose.waitUntil(20_000) { done() }
    }

    private fun has(tag: String, text: String): Boolean = compose.textsOf(tag).any { text in it }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun userIdOf(token: String): String =
        JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")

    /** The server's rows of [table] for [token]'s account, tombstones included. */
    private fun rows(token: String, table: String): List<JSONObject> = LocalSupabase.ownRows(token).getJSONArray(table).objects()

    private fun live(token: String, table: String): List<JSONObject> = rows(token, table).filter { it.isNull("deleted_at") }

    private fun ids(rows: List<JSONObject>): List<String> = rows.map { it.getString("id") }.sorted()

    /**
     * X signs a new account in and adds 몬스테라 in 거실, due today every 7 days; Y signs in, reads
     * it and records E1 (completed 3 days ago) and E2 (snoozed yesterday); X reads them on 전체 기록.
     * Returns (token, user id, Y).
     */
    private fun twoDevicesWithHistory(prefix: String): Triple<String, String, Device> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val userId = userIdOf(token)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(email, password, userId)
        compose.addPlant("몬스테라", "거실")
        compose.setWatering(1, 7, java.time.LocalDate.now().toEpochDay())
        compose.awaitTag("detail-next-due", 20_000)
        listOf("sync-detail-plant", "sync-schedule").forEach { compose.awaitGone(it, 60_000) }

        val y = Device().also { device = it }
        runBlocking {
            y.signIn(email, userId)
            assertEquals(NOTHING.copy(written = 2), y.queue.pull(userId))
            val plant = y.plants.getAll().single().id
            val due = checkNotNull(app.leafdam.data.WateringScheduleRepository(y.db).scheduleFor(plant)).nextDueEpochDay
            val now = System.currentTimeMillis()
            val zone = kotlinx.datetime.TimeZone.currentSystemDefault().id
            assertTrue(y.watering.record(WateringEvent("e1-${UUID.randomUUID()}", plant, WateringEventKind.COMPLETED, now - 3 * DAY, RecordedDate.Fixed(due - 3, zone))))
            assertTrue(y.watering.record(WateringEvent("e2-${UUID.randomUUID()}", plant, WateringEventKind.SNOOZED, now - DAY, RecordedDate.Fixed(due - 1, zone))))
            assertEquals(0, y.queue.send(userId))
        }
        assertEquals(2, live(token, "care_events").size)
        // X reads E1 and E2 on its next connection.
        compose.openHistory()
        airplaneMode(true)
        airplaneMode(false)
        afterReconnect { compose.isShown("history-1") }
        return Triple(token, userId, y)
    }

    /**
     * SYNC-09 up to the pick: Y deletes P1 with E1 and E2 and sends it while X, which has not read
     * it, records E9 and renames P1 in airplane mode; X comes back later.
     */
    private fun plantDeletedWhileTheAppRecordsOffline(prefix: String): Triple<String, String, Device> {
        val (token, userId, y) = twoDevicesWithHistory(prefix)
        val before = live(token, "care_events")
        assertEquals(2, before.size)

        runBlocking {
            assertTrue(y.plants.delete(y.plants.getAll().single().id) is PlantDeleteResult.Deleted)
            assertEquals(0, y.queue.send(userId))
        }
        assertEquals(emptyList<JSONObject>(), live(token, "plants") + live(token, "care_events") + live(token, "watering_schedules"))
        airplaneMode(true)
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitTag("today-empty", 20_000)
        compose.openPlant(1)
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-name", "몬스테라 큰 화분")
        compose.tap("save")
        compose.awaitText("detail-name", "몬스테라 큰 화분", 20_000)
        compose.awaitText("sync-detail-plant", syncLabel(SyncState.WAITING), 20_000)
        airplaneMode(false)

        // Only X is asked; until it picks it keeps P1 with E1, E2 and E9, and the server has no E9.
        // E9 (the newest, first in the history) may wait for a retry if the first send met the
        // network still coming up; it joins the plant's conflict once sent.
        val conflictLine = syncLabel(SyncState.CONFLICT)
        afterReconnect { has("sync-detail-plant", conflictLine) }
        compose.openHistory()
        afterReconnect { has("sync-history-0", conflictLine) }
        compose.awaitTag("history-2", 20_000)
        compose.tap("back")
        compose.awaitText("open-conflicts", conflictButtonLabel(1), 20_000)
        assertEquals(before.map { it.getString("id") }.sorted(), ids(rows(token, "care_events")))
        runBlocking {
            assertEquals("the device that synced first has nothing to pick", 0, y.queue.count(userId))
            assertEquals(emptyList<Any>(), DeleteConflicts(y.db).deletedPlants())
        }
        compose.tap("open-conflicts")
        compose.awaitConflict(mine = listOf("식물", "몬스테라 큰 화분", "보내지 못한 내용", "기록 2건"), theirs = listOf("식물", "삭제됨"))
        return Triple(token, userId, y)
    }

    @Test
    fun sync09KeepingThePlantDeletedLeavesNoTraceOfItOrTheOfflineRecordAnywhere() {
        val (token, userId, y) = plantDeletedWhileTheAppRecordsOffline("delete-keep")
        val versions = { rows(token, "care_events").map { it.getString("id") + "@" + it.get("server_version") }.sorted() }
        val writes = versions()
        compose.settleByDeleting()
        compose.awaitTag("plants-empty", 20_000)
        assertFalse(compose.isShown("plant-item-1"))
        // Nothing was sent: the tombstones are as Y left them, and E9 never reached the server.
        assertEquals(writes, versions())
        assertEquals(emptyList<JSONObject>(), live(token, "plants") + live(token, "care_events") + live(token, "watering_schedules"))
        assertEquals(2, rows(token, "care_events").size)
        runBlocking {
            assertEquals(NOTHING, y.queue.pull(userId))
            assertEquals(emptyList<Any>(), y.plants.getAll())
            assertEquals(0, y.queue.count(userId))
        }
        // The next connection changes nothing either.
        airplaneMode(true)
        airplaneMode(false)
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        Thread.sleep(5_000)
        compose.awaitTag("plants-empty", 20_000)
        assertFalse(compose.isShown("plant-item-1"))
        assertEquals(writes, versions())
    }

    @Test
    fun sync09BringingThePlantBackRestoresItsHistoryAndTheOfflineRecordWithTheSameIds() {
        val (token, userId, y) = plantDeletedWhileTheAppRecordsOffline("delete-revive")
        val plantId = rows(token, "plants").single().getString("id")
        val history = ids(rows(token, "care_events"))
        compose.settleConflict("deletion-keep")
        compose.awaitText("detail-name", "몬스테라 큰 화분", 20_000)
        listOf("sync-detail-plant", "sync-schedule").forEach { compose.awaitGone(it, 60_000) }
        assertFalse(compose.isShown("open-conflicts"))
        compose.openHistory()
        (0..2).forEach {
            compose.awaitTag("history-$it", 20_000)
            compose.awaitGone("sync-history-$it", 60_000)
        }

        // The server has P1 back with its id, its schedule, E1, E2 and E9: three live records, no copy.
        compose.waitUntil(60_000) { live(token, "care_events").size == 3 }
        val plants = rows(token, "plants")
        assertEquals(listOf(plantId), plants.map { it.getString("id") })
        assertEquals("몬스테라 큰 화분", plants.single().getString("name"))
        assertTrue(plants.single().isNull("deleted_at"))
        val events = live(token, "care_events")
        assertEquals(3, rows(token, "care_events").size)
        assertTrue("E1 and E2 keep their ids", ids(events).containsAll(history))
        assertEquals(1, live(token, "watering_schedules").size)
        runBlocking {
            y.queue.pull(userId)
            val plant = y.plants.getAll().single()
            assertEquals("몬스테라 큰 화분", plant.name)
            assertEquals(3, y.watering.historyFor(plant.id).size)
            assertEquals(0, y.queue.count(userId))
            assertEquals(NOTHING, y.queue.pull(userId))
        }
    }

    @Test
    fun sync08TheDeviceThatDeletedAChangedPlantIsAskedFromTheHomeScreenAndDeletingAnywayDeletesItEverywhere() {
        val (token, userId, y) = twoDevicesWithHistory("delete-anyway")
        val plantId = rows(token, "plants").single().getString("id")

        // Y waters P1 and sends it; X, which has not read it, deletes P1 in airplane mode and comes back later.
        runBlocking {
            val plant = y.plants.getAll().single().id
            val due = checkNotNull(app.leafdam.data.WateringScheduleRepository(y.db).scheduleFor(plant)).nextDueEpochDay
            val closed = y.watering.close(
                plant, due, WateringEventKind.COMPLETED, "e3-${UUID.randomUUID()}", System.currentTimeMillis(), kotlinx.datetime.TimeZone.currentSystemDefault(),
            )
            assertTrue(closed is app.leafdam.data.CloseResult.Closed)
            assertEquals(0, y.queue.send(userId))
        }
        airplaneMode(true)
        compose.openPlant(1)
        compose.tapInPlantMenu("delete-plant")
        compose.tap("confirm-delete-plant")
        compose.awaitTag("plants-empty", 20_000)
        airplaneMode(false)

        // The deletion waits: nothing of Y's is deleted, and X shows the held deletion on 내 식물.
        afterReconnect { compose.isShown("held-delete-1") }
        assertEquals(3, live(token, "care_events").size)
        assertEquals(listOf(plantId), ids(live(token, "plants")))
        runBlocking { assertEquals(0, y.queue.count(userId)) }
        compose.tap("held-delete-1")
        compose.awaitConflict(mine = listOf("식물", "삭제 대기"), theirs = listOf("식물", "몬스테라", "기록", "4건"))
        compose.settleByDeleting()
        compose.awaitGone("held-delete-1", 60_000)
        compose.awaitTag("plants-empty", 20_000)
        compose.waitUntil(60_000) { live(token, "plants").isEmpty() }
        assertEquals(emptyList<JSONObject>(), live(token, "care_events") + live(token, "watering_schedules"))
        assertEquals(3, rows(token, "care_events").size)
        runBlocking {
            assertEquals(NOTHING.copy(removed = 1), y.queue.pull(userId))
            assertEquals(emptyList<Any>(), y.plants.getAll())
            assertEquals(0, y.queue.count(userId))
        }
    }

    private fun png(): ByteArray = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    private fun insertImage(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-e2e-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        insertedImages += uri
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(png()) }
        return uri
    }

    /** An upsert of [row] into [table] on version [base], sent by another device of [token]'s account; it must apply. */
    private fun writeElsewhere(token: String, table: String, base: Long?, row: JSONObject) {
        val request = JSONObject().put("request_id", UUID.randomUUID().toString()).put("table_name", table).put("op", "upsert")
            .put("base_version", base ?: JSONObject.NULL).put("row_data", row)
        val (status, answer) = LocalSupabase.http("POST", "${LocalSupabase.api}/rest/v1/rpc/sync_write", request.toString(), bearer = token)
        assertEquals(answer, 200, status)
        assertEquals(answer, "applied", JSONObject(answer).getString("status"))
    }

    /** Another device of [userId]'s account puts its own photo on growth record [recordId]: the object, then its metadata. Returns the photo's id. */
    private fun photoElsewhere(token: String, userId: String, recordId: String): String {
        val id = UUID.randomUUID().toString()
        val path = "$userId/$id"
        val bytes = png()
        val connection = URL("${LocalSupabase.api}/storage/v1/object/growth-photos/$path").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "image/png")
        connection.setRequestProperty("x-upsert", "false")
        connection.outputStream.use { it.write(bytes) }
        val status = connection.responseCode
        connection.disconnect()
        assertEquals(200, status)
        val row = JSONObject().put("id", id).put("user_id", userId).put("record_id", recordId).put("mime_type", "image/png")
            .put("byte_size", bytes.size).put("client_added_at", java.time.Instant.now().toString()).put("upload_state", "uploaded").put("object_path", path)
        writeElsewhere(token, "growth_photos", null, row)
        return id
    }

    @Test
    fun aPhotoSentAgainAfterThePlantIsDeletedThatLosesToAnotherDevicesPhotoDoesNotHoldBackTheDeletion() {
        val email = "delete-photo-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val userId = userIdOf(token)
        LeafdamEnvironment.httpEngine = engine

        // X saves a note with a photo: the note and the photo's file go up, the photo's metadata gets a 503.
        failPhotoWrites = true
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(email, password, userId)
        compose.addPlant("몬스테라")
        compose.openPlant(1)
        compose.awaitGone("sync-detail-plant", 60_000)
        compose.tap("add-growth")
        compose.type("growth-memo", "새 잎")
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(insertImage()))
        compose.tap("pick-photo")
        compose.tap("photo-gallery")
        compose.awaitTag("form-photo", 20_000)
        compose.tap("save")
        compose.awaitTag("growth-photo-0", 20_000)
        compose.awaitGone("sync-growth-0", 60_000)
        compose.waitUntil(60_000) { 503 in photoWriteStatuses }
        compose.awaitText("photo-sync-0", photoSyncLabel(PhotoSyncStatus(SyncState.FAILED)), 60_000)
        val note = live(token, "growth_records").single()
        assertEquals(emptyList<JSONObject>(), rows(token, "growth_photos"))

        // Y puts its own photo on the note first and changes the note with it, as the app does.
        val other = photoElsewhere(token, userId, note.getString("id"))
        writeElsewhere(token, "growth_records", note.getLong("server_version"), JSONObject().put("id", note.getString("id")).put("user_id", userId).put("memo", "새 잎 (다른 기기)"))

        // X deletes the plant offline before its photo goes again; back online, the photo gets 409.
        airplaneMode(true)
        compose.tapInPlantMenu("delete-plant")
        compose.tap("confirm-delete-plant")
        compose.awaitTag("plants-empty", 20_000)
        val before = photoWriteStatuses.size
        failPhotoWrites = false
        airplaneMode(false)

        // The photo does not hold the deletion back: it reaches the server, which holds it for the
        // changed note, and X is asked on 내 식물; deleting anyway deletes it everywhere.
        afterReconnect { compose.isShown("held-delete-1") }
        assertEquals(listOf(409), photoWriteStatuses.drop(before))
        assertEquals(listOf(other), ids(live(token, "growth_photos")))
        assertEquals(1, live(token, "plants").size)
        compose.tap("held-delete-1")
        compose.awaitText("conflict-theirs", "몬스테라", 20_000)
        compose.settleByDeleting()
        compose.awaitGone("held-delete-1", 60_000)
        compose.awaitTag("plants-empty", 20_000)
        compose.waitUntil(60_000) { live(token, "plants").isEmpty() }
        assertEquals(emptyList<JSONObject>(), live(token, "growth_records") + live(token, "growth_photos"))
        assertEquals("X's photo never reached the server's metadata", listOf(other), ids(rows(token, "growth_photos")))
    }
}
