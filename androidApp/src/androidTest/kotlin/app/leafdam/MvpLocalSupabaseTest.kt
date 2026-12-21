package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.ChangeQueue
import app.leafdam.data.CloseResult
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PhotoFiles
import app.leafdam.data.PhotoPick
import app.leafdam.data.PlantRepository
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.SyncState
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Phase 1 completion criteria that no other class shows whole (docs/e2e-local.md), on the local
 * Supabase. Device X is the app on the emulator; device Y is a second client inside the test with
 * its own Room file, photo files and session. Both devices are compared row by row, by server id,
 * with each other and with the server: same rows, nothing twice.
 *
 * - E-01: a plant, a watering and a growth photo go from X to an empty Y, and from Y back to X's screens.
 * - E-02: X (real airplane mode) and Y both change while X is offline; X's first watering send after
 *   reconnecting gets HTTP 503, is shown as failed and goes again by itself with the same request id.
 * - E-09: a wrong password and a sign-in without a connection say so and keep what was typed and
 *   every record; the records reach the server once the sign-in goes through.
 *
 * Needs server settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class MvpLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("mvp-e2e-device-y.db")
    private var device: Device? = null
    private val insertedImages = mutableListOf<Uri>()

    /** While true, the app's next watering write gets HTTP 503 and never reaches the server. */
    @Volatile
    private var refuseNextCareEvent = false

    /** request_id and HTTP status of each watering write of the app, in order. */
    private val careEventWrites = CopyOnWriteArrayList<Pair<String, Int>>()

    private val engine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                if (!request.url.encodedPath.endsWith("/rpc/sync_write")) return@Interceptor chain.proceed(request)
                val body = JSONObject(Buffer().also { request.body?.writeTo(it) }.readUtf8())
                if (body.getString("table_name") != "care_events") return@Interceptor chain.proceed(request)
                val requestId = body.getString("request_id")
                if (refuseNextCareEvent) {
                    refuseNextCareEvent = false
                    careEventWrites += requestId to 503
                    return@Interceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(503).message("Service Unavailable")
                        .body("""{"code":"PGRST000","details":null,"hint":null,"message":"unavailable"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                chain.proceed(request).also { careEventWrites += requestId to it.code }
            },
        )
    }

    /** Stands in for the system photo picker, as in MainActivityTest. */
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

    /** Device Y keeps its session in memory only. */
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

    /** Another device of the account: its own Room file, photo files, session and change queue. */
    private inner class Device(file: File) {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, file.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-${file.nameWithoutExtension}").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        fun close() {
            db.close()
            runBlocking { accounts.close() }
            home.deleteRecursively()
        }
    }

    @Before
    fun freshInstallWithServer() {
        // First, so @After can always remove it (removeMonitor throws when none was ever added).
        instrumentation.addMonitor(picker)
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        airplaneMode(false)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = engine
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(picker)
        if (!LocalSupabase.configured) return
        airplaneMode(false)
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

    /** Real airplane mode on the emulator; waits until the system reports the network gone or back. */
    private fun airplaneMode(on: Boolean) {
        val fd = instrumentation.uiAutomation.executeShellCommand("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val deadline = System.currentTimeMillis() + 60_000
        while ((connectivity.activeNetwork != null) == on && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertEquals("airplane mode ${if (on) "on" else "off"}", !on, connectivity.activeNetwork != null)
    }

    private fun insertImage(color: Int): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-mvp-e2e-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        insertedImages += uri
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return uri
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

    private fun awaitTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil("a node tagged '$tag'", timeout) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitNoTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil("no node tagged '$tag'", timeout) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    /** Texts under [tag]; a card's texts are merged into its node. */
    private fun texts(tag: String): List<String> =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
        } + compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
        }

    /** Waits for [tag] to read [expected]; on timeout says what it read. */
    private fun awaitText(tag: String, expected: String, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { texts(tag).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag)}", e)
        }
    }

    /** Leaves the app and comes back: the app sends what waits, reads the server and fetches missing photos. */
    private fun leaveAndReturn() {
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
    }

    /** Every growth record card on the plant screen, as one text. */
    private fun growthTexts(): String = (0..9).flatMap { texts("growth-$it") }.joinToString(" / ")

    /** How many rows of each kind ("plant", "event", ...) [rows] has. */
    private fun kinds(rows: List<String>): Map<String, Int> = rows.groupingBy { it.substringBefore(' ') }.eachCount().toSortedMap()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val id = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        return Triple(email, token, id)
    }

    private fun signInOnTheApp(email: String, userId: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userId) }
    }

    private fun addPlantWithScheduleDueToday(name: String, interval: Int) {
        tap("add-plant")
        type("plant-name", name)
        tap("save")
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "$interval")
        type("schedule-next-in", "0")
        tap("save")
        awaitTag("detail-next-due")
        listOf("sync-detail-plant", "sync-schedule").forEach { awaitNoTag(it, 60_000) }
        tap("back")
    }

    private fun today(): Long = java.time.LocalDate.now().toEpochDay()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The object's bytes as [token]'s session reads them. */
    private fun objectBytes(path: String, token: String): ByteArray {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/authenticated/growth-photos/$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        assertEquals(path, 200, connection.responseCode)
        return connection.inputStream.use { it.readBytes() }.also { connection.disconnect() }
    }

    private suspend fun LeafdamDatabase.lines(sql: String): List<String> = useReaderConnection { connection ->
        connection.usePrepared(sql) { statement -> buildList { while (statement.step()) add(statement.getText(0)) } }
    }

    /**
     * One line per live row of [userId] on a device, named by server ids ("unsent" when the server
     * has no id for it yet), with each photo file's SHA-256: what the device shows, in a form the
     * server's rows ([serverRows]) and another device's can be compared with.
     */
    private fun deviceRows(db: LeafdamDatabase, photos: PhotoFiles, userId: String): List<String> = runBlocking {
        fun serverId(table: String, localId: String) =
            "IFNULL((SELECT server_id FROM sync_rows WHERE table_name = '$table' AND local_id = $localId), 'unsent')"
        val plant = serverId("plants", "CAST(p.id AS TEXT)")
        val mine = "p.user_id = '$userId'"
        val photoRows = db.lines(
            "SELECT f.id || ' ' || ${serverId("growth_photos", "f.id")} || ' ' || ${serverId("growth_records", "g.id")} " +
                "FROM growth_photos f JOIN growth_records g ON g.id = f.record_id JOIN plants p ON p.id = g.plant_id WHERE $mine",
        ).map { line ->
            val (localId, id, recordId) = line.split(' ')
            "photo $id $recordId ${photos.read(localId)?.let(::sha256) ?: "no-file"}"
        }
        (
            db.lines("SELECT 'plant ' || $plant || ' ' || p.name || ' ' || IFNULL(NULLIF(p.location, ''), '-') FROM plants p WHERE $mine") +
                db.lines(
                    "SELECT 'schedule ' || $plant || ' ' || w.interval_days || ' ' || w.next_due_epoch_day " +
                        "FROM watering_schedules w JOIN plants p ON p.id = w.plant_id WHERE $mine",
                ) +
                db.lines(
                    "SELECT 'event ' || ${serverId("care_events", "e.id")} || ' ' || $plant || ' ' || e.kind || ' ' || IFNULL(e.recorded_epoch_day, '-') " +
                        "FROM watering_events e JOIN plants p ON p.id = e.plant_id WHERE $mine AND e.canceled_at_epoch_ms IS NULL",
                ) +
                db.lines(
                    "SELECT 'growth ' || ${serverId("growth_records", "g.id")} || ' ' || $plant || ' ' || g.epoch_day || ' ' || g.memo " +
                        "FROM growth_records g JOIN plants p ON p.id = g.plant_id WHERE $mine",
                ) +
                photoRows
            ).sorted()
    }

    /** The app's rows of [userId], as [deviceRows] gives them. */
    private fun appRows(userId: String) = deviceRows(LeafdamEnvironment.database(context), AndroidGrowthPhotos(context), userId)

    /** The account's live rows on the server in [deviceRows]' form; photos with the stored object's SHA-256. */
    private fun serverRows(token: String): List<String> {
        val rows = LocalSupabase.ownRows(token)
        fun live(table: String) = rows.getJSONArray(table).objects().filter { it.isNull("deleted_at") }
        fun day(value: String) = LocalDate.parse(value).toEpochDays()
        fun JSONObject.textOrDash(name: String) = if (isNull(name) || getString(name).isEmpty()) "-" else getString(name)
        return (
            live("plants").map { "plant ${it.getString("id")} ${it.getString("name")} ${it.textOrDash("location")}" } +
                live("watering_schedules").map {
                    "schedule ${it.getString("plant_id")} ${it.getInt("interval_days")} ${day(it.getString("next_due_on"))}"
                } +
                live("care_events").filter { it.isNull("canceled_at") }.map {
                    val recorded = if (it.isNull("recorded_on")) "-" else day(it.getString("recorded_on")).toString()
                    "event ${it.getString("id")} ${it.getString("plant_id")} ${it.getString("kind")} $recorded"
                } +
                live("growth_records").map {
                    "growth ${it.getString("id")} ${it.getString("plant_id")} ${day(it.getString("record_date"))} ${it.getString("memo")}"
                } +
                live("growth_photos").map {
                    "photo ${it.getString("id")} ${it.getString("record_id")} ${sha256(objectBytes(it.getString("object_path"), token))}"
                }
            ).sorted()
    }

    @Test
    fun aPlantAWateringAndAGrowthPhotoGoFromEachDeviceToTheOther() {
        val (email, token, userA) = newAccount("mvp-a")

        // Device X, the app: a plant due today, watered, and a growth note with a photo; all sent.
        scenario = ActivityScenario.launch(MainActivity::class.java)
        signInOnTheApp(email, userA)
        addPlantWithScheduleDueToday("몬스테라", 7)
        tap("done-1")
        awaitTag("today-empty")
        tap("plant-item-1")
        tap("add-growth")
        type("growth-memo", "새 잎")
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(insertImage(android.graphics.Color.GREEN)))
        tap("pick-photo")
        awaitTag("growth-form-photo")
        tap("save")
        awaitTag("growth-photo-0")
        listOf("sync-detail-plant", "sync-schedule", "sync-history-0", "sync-growth-0", "photo-sync-0").forEach { awaitNoTag(it, 60_000) }
        val fromX = serverRows(token)
        assertEquals("plant, schedule, watering, note, photo", 5, fromX.size)
        assertEquals(fromX, appRows(userA))

        // Device Y starts empty, signs in and gets all of it, the photo byte for byte.
        val y = Device(deviceFile).also { device = it }
        runBlocking {
            y.signIn(email, userA)
            assertEquals(5, checkNotNull(y.queue.pull(userA)).written)
            assertEquals(1, y.queue.fetchPhotos(userA))
            assertEquals(fromX, deviceRows(y.db, y.photos, userA))

            // Y registers a plant due today and waters it, and adds a growth photo to X's plant.
            val monstera = PlantRepository(y.db).getAll().single()
            val stucky = PlantRepository(y.db).add("스투키", "베란다")
            WateringScheduleRepository(y.db).save(WateringSchedule(stucky.id, 14, today()))
            val closed = WateringRepository(y.db).close(
                stucky.id, today(), WateringEventKind.COMPLETED, "w-y-${UUID.randomUUID()}", System.currentTimeMillis(), TimeZone.currentSystemDefault(),
            )
            assertTrue(closed is CloseResult.Closed)
            val staged = y.photos.stage(insertImage(android.graphics.Color.BLUE).toString(), "p-y-${UUID.randomUUID()}", System.currentTimeMillis())
            val photo = (staged as PhotoPick.Staged).photo
            assertTrue(y.photos.keep(photo.id))
            val saved = GrowthRepository(y.db).save("g-y-${UUID.randomUUID()}", monstera.id, today(), "분갈이", photo, System.currentTimeMillis())
            assertTrue(saved is GrowthSaveResult.Saved)
            assertEquals(0, y.queue.send(userA))
        }

        // X comes back to the app: Y's note and photo on the plant it shows, Y's plant and watering on the list.
        leaveAndReturn()
        listOf("growth-photo-0", "growth-photo-1").forEach { awaitTag(it, 60_000) } // "-missing" until the file came
        val notes = growthTexts()
        assertTrue(notes, "분갈이" in notes && "새 잎" in notes)
        tap("back")
        awaitText("plant-item-2", "스투키")
        tap("plant-item-2")
        awaitText("history-0", "완료")
        tap("back")

        // X, Y and the server hold the same ten rows, nothing twice, both photos byte for byte.
        val everywhere = serverRows(token)
        assertEquals(mapOf("event" to 2, "growth" to 2, "photo" to 2, "plant" to 2, "schedule" to 2), kinds(everywhere))
        assertEquals(everywhere, appRows(userA))
        runBlocking { assertEquals(0, checkNotNull(y.queue.pull(userA)).written) }
        assertEquals(everywhere, deviceRows(y.db, y.photos, userA))
    }

    @Test
    fun changesOnBothDevicesWhileXIsOfflineMeetOnceAfterAFailedSendGoesAgain() {
        val (email, token, userA) = newAccount("mvp-offline")
        scenario = ActivityScenario.launch(MainActivity::class.java)
        signInOnTheApp(email, userA)
        addPlantWithScheduleDueToday("몬스테라", 3)
        val y = Device(deviceFile).also { device = it }
        runBlocking {
            y.signIn(email, userA)
            assertEquals(2, checkNotNull(y.queue.pull(userA)).written)
        }

        // The network goes. X completes today's watering, changes the plant and writes a note;
        // Y adds a plant and a note on the same plant. Nothing leaves either device.
        airplaneMode(true)
        tap("done-1")
        awaitTag("today-empty")
        tap("plant-item-1")
        awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        tap("edit-plant")
        type("plant-location", "창가")
        tap("save")
        awaitText("sync-detail-plant", syncLabel(SyncState.WAITING))
        tap("add-growth")
        type("growth-memo", "오프라인 메모")
        tap("save")
        awaitText("sync-growth-0", syncLabel(SyncState.WAITING))
        runBlocking {
            val monstera = PlantRepository(y.db).getAll().single()
            PlantRepository(y.db).add("스투키")
            val saved = GrowthRepository(y.db).save("g-y-${UUID.randomUUID()}", monstera.id, today(), "Y 메모", null, System.currentTimeMillis())
            assertTrue(saved is GrowthSaveResult.Saved)
        }
        assertEquals("nothing was written while offline", emptyList<Any>(), careEventWrites)

        // The network is back. X's first watering write is refused (503); X shows it failed and sends it again by itself.
        refuseNextCareEvent = true
        airplaneMode(false)
        awaitText("sync-history-0", syncLabel(SyncState.FAILED), 60_000)
        runBlocking { assertEquals(0, y.queue.send(userA)) }
        awaitNoTag("sync-history-0", 60_000)
        listOf("sync-detail-plant", "sync-growth-0", "sync-growth-1").forEach { awaitNoTag(it, 60_000) }
        assertEquals(2, careEventWrites.size)
        assertEquals("the resend is the same request", careEventWrites[0].first, careEventWrites[1].first)
        assertEquals(listOf(503, 200), careEventWrites.map { it.second })

        // Each device reads the other's changes: X on coming back to the app, Y on its next pull.
        leaveAndReturn()
        awaitText("detail-location", "창가")
        awaitTag("growth-1", 60_000)
        val notes = growthTexts()
        assertTrue(notes, "Y 메모" in notes && "오프라인 메모" in notes)
        tap("back")
        awaitText("plant-item-2", "스투키")
        runBlocking { checkNotNull(y.queue.pull(userA)) }

        // Both devices and the server: two plants, one schedule, one watering, two notes.
        val everywhere = serverRows(token)
        assertEquals(mapOf("event" to 1, "growth" to 2, "plant" to 2, "schedule" to 1), kinds(everywhere))
        assertTrue(everywhere.toString(), everywhere.any { it.startsWith("event ") && it.contains(" completed ") })
        assertTrue(everywhere.toString(), everywhere.any { it.startsWith("plant ") && it.endsWith(" 몬스테라 창가") })
        assertEquals(everywhere, appRows(userA))
        assertEquals(everywhere, deviceRows(y.db, y.photos, userA))
    }

    @Test
    fun aWrongPasswordAndASignInWithoutConnectionSaySoAndKeepEveryRecord() {
        val (email, token, userA) = newAccount("mvp-login")
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        awaitTag("plant-item-1")

        // A wrong password: the server's refusal, in words; the address stays typed.
        tap("open-account")
        type("account-email-input", email)
        type("account-password", "wrong-$password")
        tap("sign-in")
        awaitText("account-message", authProblemMessage(AuthProblem.WrongCredentials, "로그인"))
        compose.onNodeWithTag("account-email-input").assertTextEquals(email)

        // No connection: said so, nothing stored, the record kept through a restart.
        airplaneMode(true)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-message", authProblemMessage(AuthProblem.Network, "로그인"))
        tap("back")
        awaitTag("plant-item-1")
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitText("plant-item-1", "몬스테라")
        awaitText("open-account", "로그인 · 가입")
        assertEquals(emptyList<String>(), File(context.filesDir, SECRET_STORE_DIR).list()?.toList().orEmpty())

        // The connection is back: the sign-in goes through and the record reaches the server once (AB-1).
        airplaneMode(false)
        signInOnTheApp(email, userA)
        awaitText("plant-item-1", "몬스테라")
        awaitNoTag("sync-plant-1", 60_000)
        assertEquals(
            listOf("몬스테라"),
            LocalSupabase.ownRows(token).getJSONArray("plants").objects().map { it.getString("name") },
        )
    }
}
