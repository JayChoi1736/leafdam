package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.ChangeQueue
import app.leafdam.data.CloseResult
import app.leafdam.data.EditResult
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PhotoFiles
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import io.ktor.client.engine.okhttp.OkHttp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val NOW = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
private val SEOUL = TimeZone.of("Asia/Seoul")
private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

/** How long synced content may take to reach the server or the device. */
private const val SYNCED = 60_000L

/** The server tables an account's records live in. */
private val TABLES = listOf(
    "plants", "watering_schedules", "fertilizing_schedules", "repotting_schedules",
    "care_events", "care_completions", "growth_records", "growth_photos",
)

private const val EXPORTED = "기록을 내보냈어요. 식물 1개, 사진 1장."
private const val RESTORED = "기록을 복원했어요. 식물 1개, 사진 1장."
private const val NOTHING_NEW = "새로 복원할 기록이 없어요. 바꾼 것이 없어요."
private const val OTHER_ACCOUNT = "다른 계정에서 내보낸 파일이에요. 아무것도 복원하지 않았어요. 내보낸 계정으로 로그인한 뒤 다시 시도해 주세요."

private val SERVER_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/**
 * Phase 2 data moving whole, on the local Supabase (docs/e2e-local.md E-12, E-13): records of
 * every kind are exported, the app's data is cleared as a reinstall would, and the file brings
 * them back. Device X is the app on the emulator. Device Y is a second client of the same account
 * inside the test, with its own Room file, photo files and session in its own folder, which the
 * clearing leaves alone. Rows are compared as lines named by server id, with every date and time
 * and each photo file's SHA-256: X before the export, X after the restore, Y and the server.
 *
 * Account A has 몬스테라 in 거실: watering every 7 days, fertilizing every 30, repotting every 365,
 * all due today; the watering and the fertilizing done today, the repotting done and taken back,
 * and a growth note "새 잎" with a PNG photo. Account B has 스투키 on the server and on X, hidden
 * since B signed out.
 *
 * After the clearing A signs in while the app's reads of the server fail, so only the file can
 * bring the records back. They come back as they were, the queue sends each row once with no base
 * version and the server writes nothing. The next pull, a second restore and Y add nothing. A's
 * file holds nothing of B; B signs in again, gets only its own records, and A's file is refused.
 *
 * X's clock starts at 2027-01-12 08:00 in Seoul and moves with real time, so the queue's retry
 * delays pass. Needs server settings in the build; scripts/e2e_local.sh provides them and fails on
 * a skip.
 */
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q) // MediaStore.Downloads
class ReinstallLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedUnsent = LeafdamEnvironment.unsentChanges
    private val deviceHome by lazy { context.getDir("e2e-reinstall-device-y", Context.MODE_PRIVATE) }
    private var device: Device? = null
    private val downloads = mutableListOf<Uri>()
    private var realStart = 0L

    /** What clearing the app's data empties: everything the app keeps. Device Y's folder is not among them. */
    private val appData = listOf("databases", "files", "shared_prefs", "no_backup", "cache").map { File(context.dataDir, it) }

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

    /** Device Y, A's second device: its own Room file, photo files, session and change queue. */
    private inner class Device {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, File(deviceHome, "device-y.db").absolutePath).buildLeafdamDatabase()
        val photos = AndroidGrowthPhotos(context, filesDir = File(deviceHome, "files"), cacheDir = File(deviceHome, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }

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
        // First, so @After can always remove them (removeMonitor throws when none was ever added).
        instrumentation.addMonitor(saver)
        instrumentation.addMonitor(opener)
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        failReads = false
        clearAppData()
        deviceHome.listFiles()?.forEach { it.deleteRecursively() }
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
        failReads = false
        scenario?.close()
        device?.close()
        deviceHome.deleteRecursively()
        downloads.forEach { context.contentResolver.delete(it, null, null) }
        clearAppData()
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        clearAppData()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
        LeafdamEnvironment.unsentChanges = savedUnsent
        LeafdamEnvironment.clock = AppClock.System
    }

    /** As "앱 데이터 삭제" (or uninstalling) would: no database, file, preference or cache of the app is left. */
    private fun clearAppData() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        File(context.dataDir, "shared_prefs").list()?.forEach { context.deleteSharedPreferences(it.removeSuffix(".xml")) }
        appData.forEach { dir -> dir.listFiles()?.forEach { it.deleteRecursively() } }
        assertEquals(emptyList<String>(), appData.flatMap { dir -> dir.walk().filter { it.isFile }.map { it.path }.toList() })
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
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

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val id = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        return Triple(email, token, id)
    }

    /** From home: signs in through the screen (which goes back home) and waits until the device shows that account's partition. */
    private fun signIn(email: String, userId: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userId) }
    }

    /** From home: signs out (nothing waits to be sent) and goes back. */
    private fun signOut() {
        tap("open-account")
        tap("sign-out")
        awaitTag("sign-in")
        tap("back")
    }

    /** Waits until home has loaded and shows exactly these plants (by local id). */
    private fun assertHomeShows(vararg plantIds: Long, timeout: Long = 20_000) {
        fun shown() = (1L..3L).filter { compose.onAllNodesWithTag("plant-item-$it").fetchSemanticsNodes().isNotEmpty() }.toSet()
        compose.waitUntil(timeout) { compose.onAllNodesWithTag("add-plant").fetchSemanticsNodes().isNotEmpty() && shown() == plantIds.toSet() }
        compose.waitForIdle()
        assertEquals(plantIds.toSet(), shown())
    }

    private fun queued(): Int = countRows(context, "SELECT COUNT(*) FROM sync_queue")

    /** A real image, so the detail screen can draw it. */
    private val png: ByteArray = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A's records, see the class comment. The photo's file is kept before its note is saved, as the growth screen does. */
    private fun makeRecordsOfA() = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val plant = PlantRepository(database).add("몬스테라", "거실")
        val care = CareRepository(database)
        WateringScheduleRepository(database).save(WateringSchedule(plant.id, 7, TODAY))
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, TODAY))
        care.saveSchedule(CareSchedule(plant.id, CareType.REPOTTING, 365, TODAY))
        assertTrue(WateringRepository(database).close(plant.id, TODAY, WateringEventKind.COMPLETED, "w-a", NOW, SEOUL) is CloseResult.Closed)
        assertTrue(care.complete(plant.id, CareType.FERTILIZING, TODAY, "c-fertilizing", NOW + 60_000, SEOUL) is CareCloseResult.Closed)
        assertTrue(care.complete(plant.id, CareType.REPOTTING, TODAY, "c-repotting", NOW + 120_000, SEOUL) is CareCloseResult.Closed)
        assertEquals(EditResult.Done(TODAY), care.cancel("c-repotting", NOW + 180_000))
        assertTrue(AndroidGrowthPhotos(context).store("p-a", png))
        val photo = GrowthPhoto("p-a", "content://media/external/images/media/1", "image/png", png.size.toLong(), NOW)
        assertTrue(GrowthRepository(database).save("g-a", plant.id, TODAY, "새 잎", photo, NOW) is GrowthSaveResult.Saved)
    }

    /** B's records: 스투키 on the veranda, watered every 14 days from the 15th. */
    private fun makeRecordsOfB() = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val plant = PlantRepository(database).add("스투키", "베란다")
        WateringScheduleRepository(database).save(WateringSchedule(plant.id, 14, TODAY + 3))
    }

    /** A's rows with each server id as "#": every value and date the records must keep. */
    private val recordsOfA = listOf(
        "plant # 몬스테라 거실",
        "watering # 7 2027-01-19",
        "fertilizing # 30 2027-02-11",
        "repotting # 365 2027-01-12",
        "event # # completed 2027-01-11T23:00:00Z 2027-01-12 Asia/Seoul 2027-01-12 2027-01-19 - -",
        "care # # fertilizing 2027-01-11T23:01:00Z 2027-01-12 Asia/Seoul 2027-01-12 2027-02-11 -",
        "care # # repotting 2027-01-11T23:02:00Z 2027-01-12 Asia/Seoul 2027-01-12 2028-01-12 2027-01-11T23:03:00Z",
        "growth # # 2027-01-12 새 잎 2027-01-11T23:00:00Z -",
        "photo # # image/png ${png.size} 2027-01-11T23:00:00Z ${sha256(png)}",
    ).sorted()

    /** Each row [sql] reads from [db], its columns as text (null for NULL). */
    private fun read(db: LeafdamDatabase, sql: String): List<List<String?>> = runBlocking {
        db.useReaderConnection { connection ->
            connection.usePrepared(sql) { row ->
                buildList { while (row.step()) add((0 until row.getColumnCount()).map { if (row.isNull(it)) null else row.getText(it) }) }
            }
        }
    }

    /**
     * One line per row of [userId] on a device, named by server ids ("unsent" when the device has
     * none for it), with its dates (ISO), times (UTC) and each photo file's SHA-256 ("no-file"):
     * comparable with another device's and with the server's ([serverRows]).
     */
    private fun deviceRows(db: LeafdamDatabase, photos: PhotoFiles, userId: String): List<String> {
        val ids = read(db, "SELECT table_name, local_id, server_id FROM sync_rows").associate { "${it[0]} ${it[1]}" to it[2] }
        fun id(table: String, localId: String?) = ids["$table $localId"] ?: "unsent"
        fun date(epochDay: String?) = epochDay?.let { java.time.LocalDate.ofEpochDay(it.toLong()).toString() } ?: "-"
        fun time(epochMillis: String?) = epochMillis?.let { java.time.Instant.ofEpochMilli(it.toLong()).toString() } ?: "-"
        val mine = "plant_id IN (SELECT id FROM plants WHERE user_id = '$userId')"
        return (
            read(db, "SELECT id, name, location FROM plants WHERE user_id = '$userId'").map {
                "plant ${id("plants", it[0])} ${it[1]} ${it[2]?.ifEmpty { null } ?: "-"}"
            } +
                read(db, "SELECT plant_id, interval_days, next_due_epoch_day FROM watering_schedules WHERE $mine").map {
                    "watering ${id("watering_schedules", it[0])} ${it[1]} ${date(it[2])}"
                } +
                read(db, "SELECT plant_id, care_type, interval_days, next_due_epoch_day FROM care_schedules WHERE $mine").map {
                    "${it[1]} ${id("${it[1]}_schedules", it[0])} ${it[2]} ${date(it[3])}"
                } +
                read(
                    db,
                    "SELECT id, plant_id, kind, occurred_at_epoch_ms, recorded_epoch_day, recorded_zone_id, closed_due_epoch_day, " +
                        "due_after_epoch_day, canceled_at_epoch_ms, corrected_at_epoch_ms FROM watering_events WHERE $mine",
                ).map {
                    "event ${id("care_events", it[0])} ${id("plants", it[1])} ${it[2]} ${time(it[3])} ${date(it[4])} ${it[5] ?: "-"} " +
                        "${date(it[6])} ${date(it[7])} ${time(it[8])} ${time(it[9])}"
                } +
                read(
                    db,
                    "SELECT id, plant_id, care_type, occurred_at_epoch_ms, recorded_epoch_day, recorded_zone_id, closed_due_epoch_day, " +
                        "due_after_epoch_day, canceled_at_epoch_ms FROM care_completions WHERE $mine",
                ).map {
                    "care ${id("care_completions", it[0])} ${id("plants", it[1])} ${it[2]} ${time(it[3])} ${date(it[4])} ${it[5]} " +
                        "${date(it[6])} ${date(it[7])} ${time(it[8])}"
                } +
                read(db, "SELECT id, plant_id, epoch_day, memo, created_at_epoch_ms, updated_at_epoch_ms FROM growth_records WHERE $mine").map {
                    "growth ${id("growth_records", it[0])} ${id("plants", it[1])} ${date(it[2])} ${it[3]} ${time(it[4])} ${time(it[5])}"
                } +
                read(
                    db,
                    "SELECT f.id, f.record_id, f.mime_type, f.byte_size, f.added_at_epoch_ms FROM growth_photos f " +
                        "JOIN growth_records g ON g.id = f.record_id WHERE g.$mine",
                ).map {
                    val file = runBlocking { photos.read(checkNotNull(it[0])) }
                    "photo ${id("growth_photos", it[0])} ${id("growth_records", it[1])} ${it[2] ?: "-"} ${it[3]} ${time(it[4])} " +
                        (file?.let(::sha256) ?: "no-file")
                }
            ).sorted()
    }

    /** The app's rows of [userId], as [deviceRows] gives them. */
    private fun appRows(userId: String) = deviceRows(LeafdamEnvironment.database(context), AndroidGrowthPhotos(context), userId)

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    /** The object's bytes as [token]'s session reads them. */
    private fun objectBytes(path: String, token: String): ByteArray {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/authenticated/growth-photos/$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        assertEquals(path, 200, connection.responseCode)
        return connection.inputStream.use { it.readBytes() }.also { connection.disconnect() }
    }

    /** The live rows of the account behind [token] in [deviceRows]' form; photos with the stored object's SHA-256. */
    private fun serverRows(token: String): List<String> {
        val rows = LocalSupabase.ownRows(token)
        fun live(table: String) = rows.getJSONArray(table).objects().filter { it.isNull("deleted_at") }
        fun JSONObject.text(name: String) = if (isNull(name) || getString(name).isEmpty()) "-" else getString(name)
        fun JSONObject.time(name: String) = if (isNull(name)) "-" else OffsetDateTime.parse(getString(name)).toInstant().toString()
        return (
            live("plants").map { "plant ${it.getString("id")} ${it.getString("name")} ${it.text("location")}" } +
                listOf("watering", "fertilizing", "repotting").flatMap { kind ->
                    live("${kind}_schedules").map { "$kind ${it.getString("id")} ${it.getInt("interval_days")} ${it.getString("next_due_on")}" }
                } +
                live("care_events").map {
                    "event ${it.getString("id")} ${it.getString("plant_id")} ${it.getString("kind")} ${it.time("occurred_at")} ${it.text("recorded_on")} " +
                        "${it.text("recorded_zone_id")} ${it.text("closed_due_on")} ${it.text("due_after_on")} ${it.time("canceled_at")} ${it.time("corrected_at")}"
                } +
                live("care_completions").map {
                    "care ${it.getString("id")} ${it.getString("plant_id")} ${it.getString("care_type")} ${it.time("occurred_at")} ${it.text("recorded_on")} " +
                        "${it.text("recorded_zone_id")} ${it.text("closed_due_on")} ${it.text("due_after_on")} ${it.time("canceled_at")}"
                } +
                live("growth_records").map {
                    "growth ${it.getString("id")} ${it.getString("plant_id")} ${it.getString("record_date")} ${it.getString("memo")} " +
                        "${it.time("client_created_at")} ${it.time("client_updated_at")}"
                } +
                live("growth_photos").map {
                    "photo ${it.getString("id")} ${it.getString("record_id")} ${it.text("mime_type")} ${it.getLong("byte_size")} " +
                        "${it.time("client_added_at")} ${sha256(objectBytes(it.getString("object_path"), token))}"
                }
            ).sorted()
    }

    /** Each table's rows on the server as "id server_version", tombstones included. */
    private fun serverVersions(token: String): Map<String, List<String>> =
        LocalSupabase.ownRows(token).let { rows ->
            TABLES.associateWith { table -> rows.getJSONArray(table).objects().map { "${it.getString("id")} ${it.getLong("server_version")}" }.sorted() }
        }

    /** The names of the objects in the account's photo folder. */
    private fun storedObjects(token: String, userId: String): List<String> {
        val (status, answer) = LocalSupabase.http(
            "POST", "${LocalSupabase.api}/storage/v1/object/list/growth-photos", """{"prefix":"$userId","limit":100,"offset":0}""", bearer = token,
        )
        assertEquals(answer, 200, status)
        return JSONArray(answer).objects().map { it.getString("name") }
    }

    /** A new empty download, as the "save as" picker would hand out. Downloads stay when the app's data is cleared. */
    private fun newDownload(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "leafdam-reinstall-e2e-${System.nanoTime()}.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        return checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { downloads += it }
    }

    private fun ok(uri: Uri) = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))

    /** From home: exports the signed-in account's records through the account screen and goes back; returns the download. */
    private fun export(): Uri {
        val target = newDownload()
        saver.answer = ok(target)
        tap("open-account")
        tap("export")
        awaitText("account-message", EXPORTED)
        tap("back")
        return target
    }

    /** From home: picks [source] in the stubbed "open" picker on the account screen, waits for [message] and goes back. */
    private fun restore(source: Uri, message: String) {
        opener.answer = ok(source)
        val launches = opener.launches.size
        tap("open-account")
        awaitTag("restore")
        compose.onNodeWithTag("account-message").assertDoesNotExist()
        tap("restore")
        awaitText("account-message", message)
        assertEquals(launches + 1, opener.launches.size)
        tap("back")
    }

    /** Every entry of the ZIP at [uri] by name. */
    private fun entries(uri: Uri): Map<String, ByteArray> {
        val zip = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        return ZipInputStream(ByteArrayInputStream(zip)).use { input -> generateSequence { input.nextEntry }.associate { it.name to input.readBytes() } }
    }

    @Test
    fun aClearedAppGetsEveryRecordPhotoAndDateBackFromTheFileOnceAndNothingOfAnotherAccount() {
        val (emailA, tokenA, userA) = newAccount("reinstall-a")
        val (emailB, tokenB, userB) = newAccount("reinstall-b")
        launch()

        // B's records reach the server and stay on X, hidden, after B signs out.
        signIn(emailB, userB)
        makeRecordsOfB()
        awaitValue(0) { queued() }
        awaitValue(2) { serverRows(tokenB).size }
        val rowsOfB = serverRows(tokenB)
        assertEquals(rowsOfB, appRows(userB))
        signOut()

        // A's records reach the server; Y signs in as A and gets the same rows, the photo byte for byte.
        signIn(emailA, userA)
        assertHomeShows()
        makeRecordsOfA()
        awaitValue(0) { queued() }
        awaitValue(recordsOfA.size) { serverRows(tokenA).size }
        val rowsOfA = serverRows(tokenA)
        assertEquals(recordsOfA, rowsOfA.map { it.replace(SERVER_ID, "#") }.sorted())
        assertEquals(rowsOfA, appRows(userA))
        val y = Device().also { device = it }
        runBlocking {
            y.signIn(emailA, userA)
            assertEquals(recordsOfA.size, checkNotNull(y.queue.pull(userA)).written)
            assertEquals(1, y.queue.fetchPhotos(userA))
        }
        assertEquals(rowsOfA, deviceRows(y.db, y.photos, userA))
        val versions = serverVersions(tokenA)

        // A's file: exactly A's rows, nothing of B, neither account's id.
        val export = export()
        val files = entries(export)
        val data = JSONObject(checkNotNull(files["data.json"]).decodeToString())
        assertEquals(
            TABLES.associateWith { table -> versions.getValue(table).map { it.substringBefore(' ') } },
            TABLES.associateWith { table -> data.getJSONArray(table).objects().map { it.getString("id") }.sorted() },
        )
        val plantOfB = LocalSupabase.ownRows(tokenB).getJSONArray("plants").objects().single().getString("id")
        for ((name, bytes) in files) {
            val text = bytes.decodeToString()
            listOf(plantOfB, userA, userB).forEach { assertFalse("$name holds $it", it in text) }
        }

        // The app's data is cleared, B's records with it. A signs in while the app's reads of the server fail.
        scenario?.close()
        clearAppData()
        failReads = true
        launch()
        assertHomeShows()
        signIn(emailA, userA)
        compose.waitUntil("a failed pull", SYNCED) { failedReads.get() >= 1 }
        assertHomeShows()
        assertEquals(emptyList<String>(), appRows(userA))

        // The file brings back every record, date and the photo as they were, before the queue sent anything.
        val sentBefore = writes.size
        restore(export, RESTORED)
        assertEquals(rowsOfA, appRows(userA))
        assertEquals(emptyList<String>(), appRows(userB))
        assertHomeShows(1)
        tap("plant-item-1")
        awaitText("detail-name", "몬스테라")
        awaitText("detail-next-due", "2027-01-19")
        awaitText("detail-care-fertilizing", "2027-02-11")
        awaitText("detail-care-repotting", "2027-01-12")
        awaitTag("growth-photo-0")
        tap("back")

        // Each row goes once with no base version; the server answers with its own row of the same values and writes nothing.
        awaitValue(0) { queued() }
        val answeredWithTheServersRow = listOf(
            "plants", "watering_schedules", "fertilizing_schedules", "repotting_schedules",
            "care_events", "care_completions", "care_completions", "growth_records", "growth_photos",
        ).map { "$it null conflict" }.sorted()
        assertEquals(answeredWithTheServersRow, writes.drop(sentBefore).sorted())
        assertEquals(versions, serverVersions(tokenA))
        assertEquals(rowsOfA, serverRows(tokenA))
        assertEquals(listOf(versions.getValue("growth_photos").single().substringBefore(' ')), storedObjects(tokenA, userA))

        // The reads work again: the pull, a second restore and Y add nothing.
        failReads = false
        runBlocking {
            assertEquals(PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), LeafdamEnvironment.changeQueue(context)!!.pull(userA))
        }
        assertEquals(rowsOfA, appRows(userA))
        restore(export, NOTHING_NEW)
        assertEquals(0, queued())
        assertEquals(rowsOfA, appRows(userA))
        assertEquals(answeredWithTheServersRow, writes.drop(sentBefore).sorted())
        runBlocking { assertEquals(0, checkNotNull(y.queue.pull(userA)).written) }
        assertEquals(rowsOfA, deviceRows(y.db, y.photos, userA))
        assertEquals(versions, serverVersions(tokenA))

        // B signs in again: its own records come from the server, A's file is refused, and nothing crosses either way.
        signOut()
        signIn(emailB, userB)
        assertHomeShows(2, timeout = SYNCED)
        awaitValue(rowsOfB) { appRows(userB) }
        restore(export, OTHER_ACCOUNT)
        assertHomeShows(2)
        assertEquals(0, queued())
        assertEquals(rowsOfB, appRows(userB))
        assertEquals(rowsOfB, serverRows(tokenB))
        assertEquals(rowsOfA, appRows(userA))
        assertEquals(rowsOfA, serverRows(tokenA))
        assertEquals(versions, serverVersions(tokenA))
    }
}
