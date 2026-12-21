package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.ChangeQueue
import app.leafdam.data.CloseResult
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.SyncState
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.okhttp.OkHttp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.time.Instant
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val NOW = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
private val SEOUL = TimeZone.of("Asia/Seoul")
private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

/** How long synced content may take to reach the server or the screen after a sign-in, a reinstall or a restore. */
private const val SYNCED = 60_000L

/** The server tables the records of these tests live in, in the order the change queue sends them. */
private val TABLES = listOf("plants", "watering_schedules", "care_events", "growth_records", "growth_photos")

private const val RESTORED = "기록을 복원했어요. 식물 1개, 사진 1장."
private const val NOTHING_NEW = "새로 복원할 기록이 없어요. 바꾼 것이 없어요."
private const val OTHER_ACCOUNT = "다른 계정에서 내보낸 파일이에요. 아무것도 복원하지 않았어요. 내보낸 계정으로 로그인한 뒤 다시 시도해 주세요."

/**
 * "기록 복원하기" against the local Supabase (docs/export-format.md). Device X is the app on the
 * emulator: its records are exported through the account screen to a real MediaStore download, the
 * app is "reinstalled" (database, photo files and stored session deleted), X signs in again and the
 * file is restored through the screen. The system "save as" and "open" pickers are stubbed and
 * answer with that download. The records are one plant 몬스테라 in 거실 watered every 3 days, one
 * completed watering, and a growth note "새 잎" with a PNG photo.
 *
 * - Records that never left the device (the app's requests get no answer) reach the server through
 *   the change queue after the restore, once each, with the file's ids; restoring again adds nothing.
 * - After a reinstall the server's records come in by the pull and the file adds nothing; another
 *   account's file is refused.
 * - Restored before the pull brought the server's rows: each row is sent with no base version, the
 *   server answers with its own row of the same values and nothing is written twice.
 * - A plant renamed on the server by device Y (a second client inside the test with its own Room
 *   file and session) since the export is one conflict; its records still settle, and taking the
 *   other device's value writes nothing.
 *
 * X's clock starts at 2027-01-12 08:00 in Seoul and moves with real time, so the queue's retry
 * delays pass. The rule is the v2 one, as in [AccountRestoreScreenTest]. Needs server settings in
 * the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q) // MediaStore.Downloads
class RestoreLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedUnsent = LeafdamEnvironment.unsentChanges
    private val keptPhotos = File(context.filesDir, "growth-photos")
    private val deviceFile = context.getDatabasePath("restore-e2e-device-y.db")
    private var device: Device? = null
    private val targets = mutableListOf<Uri>()
    private var realStart = 0L

    /** While true, the app's requests get no answer, while the test's own calls (device Y) still reach the server. */
    @Volatile
    private var appOffline = false

    /** While true, the app's rpc/read_own_rows gets HTTP 503 and never reaches the server: its pull brings nothing. */
    @Volatile
    private var failReads = false
    private val failedReads = AtomicInteger()

    /** Each rpc/sync_write of the app that the server answered: "table base_version status". */
    private val writes = CopyOnWriteArrayList<String>()

    private val engine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                if (appOffline) throw IOException("the app is offline")
                val path = request.url.encodedPath
                if (failReads && path.endsWith("/rpc/read_own_rows")) {
                    failedReads.incrementAndGet()
                    return@Interceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(503).message("Service Unavailable")
                        .body("""{"code":"PGRST000","details":null,"hint":null,"message":"unavailable"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                if (!path.endsWith("/rpc/sync_write")) return@Interceptor chain.proceed(request)
                val body = JSONObject(Buffer().also { request.body?.writeTo(it) }.readUtf8())
                val response = chain.proceed(request)
                val status = runCatching { JSONObject(response.peekBody(1L shl 20).string()).getString("status") }.getOrDefault("http ${response.code}")
                val base = if (body.isNull("base_version")) "null" else body.get("base_version").toString()
                writes += "${body.getString("table_name")} $base $status"
                response
            },
        )
    }

    /** Stands in for the system picker of [action] ("save as" or "open"); nothing else is intercepted. */
    private class PickerStub(private val action: String) : Instrumentation.ActivityMonitor() {
        @Volatile
        var answer: Instrumentation.ActivityResult? = null
        val launches = CopyOnWriteArrayList<Intent>()

        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != action) return null
            launches += intent
            return answer
        }
    }

    private val saver = PickerStub(Intent.ACTION_CREATE_DOCUMENT)
    private val opener = PickerStub(Intent.ACTION_OPEN_DOCUMENT)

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

    /** Device Y, X's second device: its own Room file, photo files, session and change queue. */
    private inner class Device {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, deviceFile.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-restore-device-y").also { it.deleteRecursively() }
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
        // First, so @After can always remove them (removeMonitor throws when none was ever added).
        instrumentation.addMonitor(saver)
        instrumentation.addMonitor(opener)
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        appOffline = false
        failReads = false
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = engine
        LeafdamEnvironment.unsentChanges = null
        // 2027-01-12 08:00 in Seoul at the start and moving with real time, so the queue's retry delays still pass.
        realStart = System.currentTimeMillis()
        LeafdamEnvironment.clock = AppClock({ NOW + (System.currentTimeMillis() - realStart) }, { SEOUL })
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(saver)
        instrumentation.removeMonitor(opener)
        if (!LocalSupabase.configured) return
        appOffline = false
        failReads = false
        scenario?.close()
        device?.close()
        wipe()
        targets.forEach { context.contentResolver.delete(it, null, null) }
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
        LeafdamEnvironment.unsentChanges = savedUnsent
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun wipe() {
        uninstall()
        context.deleteDatabase(deviceFile.absolutePath)
    }

    /** Database, kept photo files and stored session: what an uninstall takes. */
    private fun uninstall() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        keptPhotos.deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Closes the app, deletes what an uninstall deletes and opens it again; the downloads stay. */
    private fun reinstall() {
        scenario?.close()
        uninstall()
        assertEquals(emptyList<String>(), keptPhotos.list()?.toList().orEmpty())
        launch()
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

    /** Texts under [tag]; a card's or button's texts are merged into its node. */
    private fun texts(tag: String): List<String> =
        listOf(false, true).flatMap { unmerged ->
            compose.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().map { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
            }
        }

    /** Waits for [tag] to read [expected]; on timeout says what it read. */
    private fun awaitText(tag: String, expected: String, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { texts(tag).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag)}", e)
        }
    }

    /** Polls [actual] until it is [expected]; on timeout fails with what it was last. */
    private fun <T> awaitValue(expected: T, timeout: Long = SYNCED, actual: () -> T) {
        val deadline = System.currentTimeMillis() + timeout
        var last = actual()
        while (last != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
            last = actual()
        }
        assertEquals(expected, last)
    }

    private fun activePartition(): Partition = runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val id = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        return Triple(email, token, id)
    }

    /** From home: signs in through the screen and waits until the device shows that account's partition. */
    private fun signIn(email: String, userId: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { activePartition() == Partition.Account(userId) }
    }

    /** Waits until home has loaded and shows exactly these plants (by id). */
    private fun assertHomeShows(vararg plantIds: Long, timeout: Long = 20_000) {
        fun shown() = (1L..3L).filter { compose.onAllNodesWithTag("plant-item-$it").fetchSemanticsNodes().isNotEmpty() }.toSet()
        compose.waitUntil(timeout) { compose.onAllNodesWithTag("add-plant").fetchSemanticsNodes().isNotEmpty() && shown() == plantIds.toSet() }
        compose.waitForIdle()
        assertEquals(plantIds.toSet(), shown())
    }

    /** Each row [sql] reads from the app's Room file, its columns joined by " ". */
    private fun rows(sql: String): List<String> = runBlocking {
        LeafdamEnvironment.database(context).useReaderConnection { connection ->
            connection.usePrepared(sql) { row ->
                buildList { while (row.step()) add((0 until row.getColumnCount()).joinToString(" ") { if (row.isNull(it)) "null" else row.getText(it) }) }
            }
        }
    }

    private fun queued(): Int = countRows(context, "SELECT COUNT(*) FROM sync_queue")

    /** A real image, so the detail screen can draw it. */
    private val png: ByteArray = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    /**
     * The signed-in account's records: 몬스테라 in 거실 watered every 3 days, watered today, and a
     * growth note "새 잎" with a photo. The photo's file is kept before its note is saved, as the
     * growth screen does, so the queue never meets a photo without its file.
     */
    private fun makeRecords() = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val plant = PlantRepository(database).add("몬스테라", "거실")
        WateringScheduleRepository(database).save(WateringSchedule(plant.id, 3, TODAY))
        assertTrue(WateringRepository(database).close(plant.id, TODAY, WateringEventKind.COMPLETED, "w-a", NOW, SEOUL) is CloseResult.Closed)
        assertTrue(AndroidGrowthPhotos(context).store("p-a", png))
        val photo = GrowthPhoto("p-a", "content://media/external/images/media/1", "image/png", png.size.toLong(), NOW)
        assertTrue(GrowthRepository(database).save("g-a", plant.id, TODAY, "새 잎", photo, NOW) is GrowthSaveResult.Saved)
    }

    /** A new empty download, as the "save as" picker would hand out. */
    private fun newDownload(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "leafdam-restore-e2e-${System.nanoTime()}.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        return checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { targets += it }
    }

    private fun ok(uri: Uri) = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))

    /** From home: exports the signed-in account's records through the account screen and goes back; returns the download. */
    private fun export(): Uri {
        val target = newDownload()
        saver.answer = ok(target)
        tap("open-account")
        tap("export")
        awaitText("account-message", "기록을 내보냈어요. 식물 1개, 사진 1장.")
        tap("back")
        return target
    }

    /** On the account screen: picks [source] in the stubbed "open" picker and waits for [message]. */
    private fun restore(source: Uri, message: String) {
        opener.answer = ok(source)
        val launches = opener.launches.size
        awaitTag("restore")
        compose.onNodeWithTag("account-message").assertDoesNotExist()
        tap("restore")
        awaitText("account-message", message)
        assertEquals(launches + 1, opener.launches.size)
    }

    /** The id of each table's one row in the file's data.json. */
    private fun fileIds(export: Uri): Map<String, String> {
        val zip = checkNotNull(context.contentResolver.openInputStream(export)).use { it.readBytes() }
        val data = ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            generateSequence { input.nextEntry }.first { it.name == "data.json" }
            JSONObject(input.readBytes().decodeToString())
        }
        return TABLES.associateWith { table -> data.getJSONArray(table).objects().single().getString("id") }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    /** Every row of each table on the server, tombstones included, as the account behind [token] reads it. */
    private fun serverRows(token: String): Map<String, List<JSONObject>> =
        LocalSupabase.ownRows(token).let { rows -> TABLES.associateWith { rows.getJSONArray(it).objects() } }

    /** How many live rows each table has on the server. */
    private fun liveCounts(token: String): Map<String, Int> = serverRows(token).mapValues { (_, rows) -> rows.count { it.isNull("deleted_at") } }

    /** Each table's rows on the server as "id server_version", tombstones included. */
    private fun serverVersions(token: String): Map<String, List<String>> =
        serverRows(token).mapValues { (_, rows) -> rows.map { "${it.getString("id")} ${it.getLong("server_version")}" } }

    /** Each table's rows this device knows on the server, as [serverVersions] gives them ("null" when not confirmed). */
    private fun deviceVersions(): Map<String, List<String>> =
        TABLES.associateWith { table -> rows("SELECT server_id, server_version FROM sync_rows WHERE table_name = '$table' ORDER BY server_id") }

    /** The names of the objects in the account's photo folder. */
    private fun storedObjects(token: String, userId: String): List<String> {
        val (status, answer) = LocalSupabase.http(
            "POST", "${LocalSupabase.api}/storage/v1/object/list/growth-photos", """{"prefix":"$userId","limit":100,"offset":0}""", bearer = token,
        )
        assertEquals(answer, 200, status)
        return JSONArray(answer).objects().map { it.getString("name") }
    }

    /** The object's bytes as [token]'s session reads them. */
    private fun objectBytes(path: String, token: String): ByteArray {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/authenticated/growth-photos/$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        assertEquals(path, 200, connection.responseCode)
        return connection.inputStream.use { it.readBytes() }.also { connection.disconnect() }
    }

    /** X online makes the records and waits until the server has each of them once and nothing waits; returns the server's versions. */
    private fun recordsOnTheServer(token: String): Map<String, List<String>> {
        makeRecords()
        awaitValue(0) { queued() }
        awaitValue(TABLES.associateWith { 1 }) { liveCounts(token) }
        return serverVersions(token)
    }

    /** The same rows with no conflict: what every row sent with no base version gets from a server that has it. */
    private fun answeredWithTheServersRow(): List<String> = TABLES.map { "$it null conflict" }

    @Test
    fun recordsThatNeverLeftTheDeviceReachTheServerThroughTheRestore() {
        val (email, token, userX) = newAccount("restore-offline")
        launch()
        signIn(email, userX)

        // The app's requests get no answer: the records exist only on the device and in the file.
        appOffline = true
        makeRecords()
        val export = export()
        val ids = fileIds(export)
        assertEquals(5, queued())
        assertEquals(TABLES.associateWith { emptyList<String>() }, serverVersions(token))
        assertEquals(emptyList<String>(), storedObjects(token, userX))

        appOffline = false
        reinstall()
        signIn(email, userX)
        assertHomeShows()

        val before = writes.size
        tap("open-account")
        restore(export, RESTORED)
        awaitValue(0) { queued() }
        awaitValue(TABLES.associateWith { 1 }) { liveCounts(token) }

        // Each row once, created by the restore at version 1 under the file's id.
        val versions = TABLES.associateWith { listOf("${ids.getValue(it)} 1") }
        assertEquals(versions, serverVersions(token))
        assertEquals(versions, deviceVersions())
        assertEquals(TABLES.map { "$it null applied" }, writes.drop(before))
        val server = serverRows(token).mapValues { (_, rows) -> rows.single() }
        val plantId = ids.getValue("plants")
        val photoId = ids.getValue("growth_photos")
        server.getValue("plants").let { assertEquals("$plantId 몬스테라 거실", "${it.getString("id")} ${it.getString("name")} ${it.getString("location")}") }
        server.getValue("watering_schedules").let {
            assertEquals("$plantId 3 2027-01-15", "${it.getString("plant_id")} ${it.getInt("interval_days")} ${it.getString("next_due_on")}")
        }
        server.getValue("care_events").let {
            assertEquals(
                "$plantId completed 2027-01-11T23:00:00Z 2027-01-12 Asia/Seoul",
                "${it.getString("plant_id")} ${it.getString("kind")} ${OffsetDateTime.parse(it.getString("occurred_at")).toInstant()} " +
                    "${it.getString("recorded_on")} ${it.getString("recorded_zone_id")}",
            )
        }
        server.getValue("growth_records").let {
            assertEquals("$plantId 2027-01-12 새 잎", "${it.getString("plant_id")} ${it.getString("record_date")} ${it.getString("memo")}")
        }
        server.getValue("growth_photos").let {
            assertEquals(
                "${ids.getValue("growth_records")} uploaded ${png.size} image/png $userX/$photoId",
                "${it.getString("record_id")} ${it.getString("upload_state")} ${it.getLong("byte_size")} ${it.getString("mime_type")} ${it.getString("object_path")}",
            )
        }
        assertEquals(listOf(photoId), storedObjects(token, userX))
        assertArrayEquals(png, objectBytes("$userX/$photoId", token))

        // The same file again adds nothing, here or on the server.
        tap("back")
        tap("open-account")
        restore(export, NOTHING_NEW)
        assertEquals(0, queued())
        assertEquals(versions, serverVersions(token))
        assertEquals(versions, deviceVersions())
        tap("back")
        assertHomeShows(1)
    }

    @Test
    fun afterAReinstallTheServersRecordsComeInAndTheFileAddsNothingAndAnotherAccountIsRefused() {
        val (email, token, userX) = newAccount("restore-pulled")
        launch()
        signIn(email, userX)
        val sent = recordsOnTheServer(token)
        val export = export()
        val ids = fileIds(export)
        assertEquals(TABLES.associateWith { listOf(ids.getValue(it)) }, sent.mapValues { (_, rows) -> rows.map { it.substringBefore(' ') } })

        // The pull brings the records back.
        reinstall()
        signIn(email, userX)
        assertHomeShows(1, timeout = SYNCED)
        awaitValue(sent) { deviceVersions() }

        val before = writes.size
        tap("open-account")
        restore(export, NOTHING_NEW)
        assertEquals(0, queued())
        assertEquals(sent, serverVersions(token))
        assertEquals(sent, deviceVersions())
        assertEquals(emptyList<String>(), writes.drop(before))

        // Another account signs in on this device and gets nothing of X's file.
        tap("sign-out")
        awaitTag("sign-in")
        tap("back")
        val (emailY, tokenY, userY) = newAccount("restore-other")
        signIn(emailY, userY)
        assertHomeShows()
        tap("open-account")
        restore(export, OTHER_ACCOUNT)
        assertEquals(TABLES.associateWith { emptyList<String>() }, serverVersions(tokenY))
        assertEquals(0, countRows(context, "SELECT COUNT(*) FROM plants WHERE user_id = '$userY'"))
        assertEquals(0, queued())
        assertEquals(sent, serverVersions(token))
        tap("back")
        assertHomeShows()
    }

    @Test
    fun restoringBeforeTheServersRowsCameInWritesNothingTwice() {
        val (email, token, userX) = newAccount("restore-early")
        launch()
        signIn(email, userX)
        val sent = recordsOnTheServer(token)
        val export = export()
        val photoId = fileIds(export).getValue("growth_photos")

        // After the reinstall the app's reads of the server fail: the sign-in's pull brings nothing.
        failReads = true
        reinstall()
        signIn(email, userX)
        compose.waitUntil("a failed pull", SYNCED) { failedReads.get() >= 1 }
        assertHomeShows()
        assertEquals(TABLES.associateWith { 1 }, liveCounts(token))

        val before = writes.size
        tap("open-account")
        restore(export, RESTORED)
        awaitValue(0) { queued() }

        // Each row went once with no base version; the server answered with its own row and wrote nothing.
        assertEquals(answeredWithTheServersRow(), writes.drop(before))
        assertEquals(sent, serverVersions(token))
        assertEquals(sent, deviceVersions())
        assertEquals(listOf(photoId), storedObjects(token, userX))

        tap("back")
        assertHomeShows(1)
        tap("plant-item-1")
        awaitText("detail-name", "몬스테라")
        awaitTag("growth-0")
        awaitTag("history-0")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithTag("open-conflicts", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithTag("sync-detail-plant", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasText("충돌", substring = true), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun aPlantRenamedOnTheServerSinceTheExportIsOneConflictAndItsRecordsStillGo() {
        val (email, token, userX) = newAccount("restore-renamed")
        launch()
        signIn(email, userX)
        val sent = recordsOnTheServer(token)
        val export = export()
        val plantId = fileIds(export).getValue("plants")
        assertEquals(listOf("$plantId 1"), sent.getValue("plants"))

        failReads = true
        reinstall()
        signIn(email, userX)
        compose.waitUntil("a failed pull", SYNCED) { failedReads.get() >= 1 }
        assertHomeShows()

        // Device Y renames the plant on the server.
        val y = Device().also { device = it }
        runBlocking {
            y.signIn(email, userX)
            assertEquals(PullResult(written = 5, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userX))
            val plant = PlantRepository(y.db).getAll().single()
            PlantRepository(y.db).update(plant.copy(name = "몬스테라 델리시오사"))
            assertEquals(0, y.queue.send(userX))
        }
        val renamed = sent + ("plants" to listOf("$plantId 2"))
        assertEquals(renamed, serverVersions(token))
        assertEquals("몬스테라 델리시오사 거실", serverRows(token).getValue("plants").single().let { "${it.getString("name")} ${it.getString("location")}" })

        // The plant waits for the user; its records settle, nothing is written.
        val before = writes.size
        tap("open-account")
        restore(export, RESTORED)
        awaitValue(listOf("plants conflict")) { rows("SELECT table_name, state FROM sync_queue") }
        assertEquals(answeredWithTheServersRow(), writes.drop(before))
        assertEquals(renamed, serverVersions(token))
        assertEquals(renamed, deviceVersions())

        // The other device's value is taken: nothing is written and nothing waits.
        tap("back")
        tap("plant-item-1")
        awaitText("sync-detail-plant", syncLabel(SyncState.CONFLICT))
        awaitText("detail-name", "몬스테라")
        awaitText("open-conflicts", conflictButtonLabel(1))
        tap("open-conflicts")
        awaitText("conflict-mine-0", "이 기기 값: 몬스테라 · 장소 거실")
        awaitText("conflict-theirs-0", "다른 기기 값: 몬스테라 델리시오사 · 장소 거실")
        tap("take-theirs-0")
        awaitText("detail-name", "몬스테라 델리시오사")
        awaitNoTag("sync-detail-plant")
        assertEquals(listOf("몬스테라 델리시오사 거실"), rows("SELECT name, location FROM plants"))
        assertEquals(0, queued())
        assertEquals(renamed, serverVersions(token))
        assertEquals(renamed, deviceVersions())
        assertEquals(answeredWithTheServersRow(), writes.drop(before))
    }
}
