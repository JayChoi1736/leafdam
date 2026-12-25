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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.CloseResult
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.sha256Hex
import app.leafdam.ui.NOTE_RESTORE
import app.leafdam.ui.reviveNotice
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER_A = "11111111-1111-1111-1111-111111111111"
private const val USER_B = "22222222-2222-2222-2222-222222222222"
private const val EMAIL_A = "a@leafdam.test"
private const val EMAIL_B = "b@leafdam.test"
private val NOW = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
private val SEOUL = TimeZone.of("Asia/Seoul")
private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()
private val RESTORED = "기록을 복원했어요" to "식물 1개와 사진 1장을 더했어요."
private val NOTHING_NEW = "새로 더할 기록이 없어요" to "기존 기록은 그대로예요."
private val OTHER_ACCOUNT = "다른 계정의 백업 파일이에요" to "아무것도 복원하지 않았어요. 백업을 만든 계정으로 로그인한 뒤 다시 시도해 주세요."
private val DAMAGED = "백업 파일을 읽을 수 없어요" to "잎담 백업 파일이 아니거나 읽을 수 없는 파일이에요. 아무것도 복원하지 않았어요."
private val NEXT_DUE = LocalDate.parse("2027-01-15").toEpochDays()

/** The tables a restore writes, for "nothing restored" and "nothing added" checks. */
private val RESTORED_TABLES = listOf("plants", "watering_schedules", "watering_events", "growth_records", "growth_photos", "sync_rows", "sync_queue")

private val LOCAL_TABLES = RESTORED_TABLES + listOf("care_schedules", "care_completions", "active_account")

/**
 * "기록 복원" on the account screen (docs/export-format.md) through the real activity and Room
 * file: A's records are exported through the screen to a real MediaStore download, the app is
 * "reinstalled" (database, photo files and stored session deleted) and the file is restored through
 * the screen. The system "save as" and "open" pickers are stubbed and answer with that download, a
 * changed copy, or a cancel. The account server is a fake that signs in a@ as A and b@ as B, and
 * [UnsentChanges.None] keeps anything from being sent: restored rows wait in the change queue.
 *
 * The rule is the v2 one, as in [AccountExportScreenTest]: it continues the screen's coroutines on
 * the main thread.
 */
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q) // MediaStore.Downloads
class AccountRestoreScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val saved = Triple(LeafdamEnvironment.serverConfig, LeafdamEnvironment.httpEngine, LeafdamEnvironment.unsentChanges)
    private val keptPhotos = File(context.filesDir, "growth-photos")
    private val targets = mutableListOf<Uri>()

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

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /** Password sign-in answers with a session of the account the email names; sign-out is accepted. */
    private val fakeServer = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        when {
            request.url.encodedPath.endsWith("/logout") -> respond("", HttpStatusCode.NoContent)
            request.url.encodedPath.endsWith("/token") && request.url.parameters["grant_type"] == "password" -> {
                val email = Regex("\"email\":\"([^\"]+)\"").find(body)!!.groupValues[1]
                val userId = mapOf(EMAIL_A to USER_A, EMAIL_B to USER_B).getValue(email)
                respond(
                    """{"access_token":"${jwt(userId)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-$userId",""" +
                        """"user":{"id":"$userId","aud":"authenticated","role":"authenticated","email":"$email"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
            else -> error("unexpected request ${request.url}")
        }
    }

    @Before
    fun freshInstall() {
        instrumentation.addMonitor(saver)
        instrumentation.addMonitor(opener)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.unsentChanges = UnsentChanges.None // nothing is sent; restored rows wait
        LeafdamEnvironment.clock = AppClock({ NOW }, { SEOUL })
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(saver)
        instrumentation.removeMonitor(opener)
        scenario?.close()
        wipe()
        targets.forEach { context.contentResolver.delete(it, null, null) }
        LeafdamEnvironment.serverConfig = saved.first
        LeafdamEnvironment.httpEngine = saved.second
        LeafdamEnvironment.unsentChanges = saved.third
        LeafdamEnvironment.clock = AppClock.System
    }

    /** Database, kept photo files and stored session: what an uninstall takes. */
    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        keptPhotos.deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Closes the app, deletes what an uninstall deletes and opens it again; the downloads stay. */
    private fun reinstall() {
        scenario?.close()
        wipe()
        assertEquals(emptyList<String>(), keptPhotos.list()?.toList().orEmpty())
        launch()
    }

    private fun activePartition(): Partition = runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

    private fun signIn(email: String) {
        compose.openAccount()
        compose.typeAccount(email, "local-only-pw")
        compose.submitSignIn()
        val userId = mapOf(EMAIL_A to USER_A, EMAIL_B to USER_B).getValue(email)
        compose.waitUntil(10_000) { activePartition() == Partition.Account(userId) }
        compose.awaitSignedIn(email)
    }

    /** Waits until 내 식물 has loaded and shows exactly these plants (by id). */
    private fun assertPlantsShown(vararg plantIds: Long) {
        fun shown() = (1L..3L).filter { compose.isShown("plant-item-$it") }.toSet()
        compose.openTab(Tab.PLANTS)
        compose.waitUntil(10_000) { compose.isShown("add-plant") && shown() == plantIds.toSet() }
        compose.waitForIdle()
        assertEquals(plantIds.toSet(), shown())
    }

    /** Each row [sql] reads from the app's Room file, its columns joined by " | ". */
    private fun rows(sql: String): List<String> = runBlocking {
        LeafdamEnvironment.database(context).useReaderConnection { connection ->
            connection.usePrepared(sql) { row ->
                buildList { while (row.step()) add((0 until row.getColumnCount()).joinToString(" | ") { if (row.isNull(it)) "null" else row.getText(it) }) }
            }
        }
    }

    /** How many rows each table a restore writes holds now. */
    private fun counts(): Map<String, Int> = RESTORED_TABLES.associateWith { countRows(context, "SELECT COUNT(*) FROM $it") }

    /** The values a restore must bring back as they were, by what they are. */
    private fun recordValues(): Map<String, List<String>> = mapOf(
        "plant" to rows("SELECT name, location FROM plants"),
        "schedule" to rows("SELECT interval_days, next_due_epoch_day FROM watering_schedules"),
        "watering" to rows(
            "SELECT occurred_at_epoch_ms, recorded_epoch_day, recorded_zone_id, closed_due_epoch_day, due_after_epoch_day FROM watering_events",
        ),
        "growth" to rows("SELECT epoch_day, memo, created_at_epoch_ms FROM growth_records"),
        "photo" to rows("SELECT mime_type, byte_size, added_at_epoch_ms FROM growth_photos"),
    )

    /** The kept file of the one photo row. */
    private fun photoFile(): File = File(keptPhotos, rows("SELECT id FROM growth_photos").single())

    /** A real image, so the detail screen draws it. */
    private val png: ByteArray = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    /** A plant with a location, a watering schedule, a completed watering, and a growth note with a memo and a photo; [key] names its records. */
    private fun makeRecords(name: String = "몬스테라", key: String = "a") = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val plant = PlantRepository(database).add(name, "거실")
        WateringScheduleRepository(database).save(WateringSchedule(plant.id, 3, TODAY))
        assertTrue(WateringRepository(database).close(plant.id, TODAY, WateringEventKind.COMPLETED, "w-$key", NOW, SEOUL) is CloseResult.Closed)
        val photo = GrowthPhoto("p-$key", "content://media/external/images/media/1", "image/png", png.size.toLong(), NOW)
        assertTrue(GrowthRepository(database).save("g-$key", plant.id, TODAY, "새 잎", photo, NOW) is GrowthSaveResult.Saved)
        assertTrue(AndroidGrowthPhotos(context).store("p-$key", png))
    }

    /** A new download holding [bytes], or empty, as the pickers would hand out. */
    private fun newDownload(bytes: ByteArray? = null): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "leafdam-restore-test-${System.nanoTime()}.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { targets += it }
        if (bytes != null) checkNotNull(context.contentResolver.openOutputStream(uri, "w")).use { it.write(bytes) }
        return uri
    }

    private fun bytesOf(uri: Uri): ByteArray = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun ok(uri: Uri) = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))

    /** Signs in A on a fresh app, makes A's records and exports them through the screen; returns the download. */
    private fun exportA(): Uri {
        launch()
        signIn(EMAIL_A)
        makeRecords()
        val target = newDownload()
        saver.answer = ok(target)
        compose.openBackup()
        compose.tap("export")
        compose.awaitBackupResult("백업 파일을 저장했어요", "식물 1개와 사진 1장이 들어 있어요.")
        return target
    }

    /** On the backup page: picks [source] in the stubbed "open" picker and waits for [result]. */
    private fun restore(source: Uri, result: Pair<String, String>) {
        opener.answer = ok(source)
        val launches = opener.launches.size
        compose.awaitTag("restore")
        compose.onNodeWithTag("account-message").assertDoesNotExist()
        compose.askRestore()
        compose.awaitBackupResult(result.first, result.second)
        assertEquals(launches + 1, opener.launches.size)
    }

    /** The account deleted the plant that came back: the result says there is something left to pick and leads to it. */
    @Test
    fun aRestoredPlantTheAccountDeletedLeadsFromTheResultToThePick() {
        val export = exportA()
        reinstall()
        signIn(EMAIL_A)
        compose.openBackup()
        restore(export, RESTORED)
        assertFalse(compose.isShown("backup-conflicts"))
        runBlocking {
            val database = LeafdamEnvironment.database(context)
            val gone = "{\"status\":\"conflict\",\"server_version\":3,\"row\":{\"id\":\"p\",\"server_version\":3,\"deleted_at\":\"2027-01-12T00:00:00+00:00\"}}"
            database.useWriterConnection { connection ->
                connection.usePrepared("UPDATE sync_queue SET state = 'conflict', answer = '$gone' WHERE table_name = 'plants'") { it.step() }
            }
            database.invalidationTracker.refreshAsync()
        }
        compose.awaitText("backup-conflicts", reviveNotice(1))
        compose.tap("backup-open-conflicts")
        compose.awaitText("conflict-title", "계정에서는 지워진 식물이에요")
        compose.tap("back")
        compose.awaitTag("backup-conflicts")
        compose.tap("backup-done")
        compose.awaitTag("restore")
    }

    /** Nothing of the file is on the device: no plant, photo, server id or waiting change, and no photo file. */
    private fun assertNothingRestored() {
        for (table in listOf("plants", "growth_photos", "sync_rows", "sync_queue")) {
            assertEquals(table, 0, countRows(context, "SELECT COUNT(*) FROM $table"))
        }
        assertEquals(emptyList<String>(), keptPhotos.list()?.toList().orEmpty())
        compose.tap("back")
        assertPlantsShown()
    }

    private fun entriesOf(zip: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(ByteArrayInputStream(zip)).use { input ->
        generateSequence { input.nextEntry }.map { it.name to input.readBytes() }.toList()
    }

    /** [zip] rebuilt in the same order, with entry [name]'s bytes passed through [change]. */
    private fun rebuilt(zip: ByteArray, name: String, change: (ByteArray) -> ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { output ->
            entriesOf(zip).forEach { (entryName, bytes) ->
                output.putNextEntry(ZipEntry(entryName))
                output.write(if (entryName == name) change(bytes) else bytes)
                output.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun afterAReinstallTheSavedFileBringsBackTheRecordsAndThePhoto() {
        val export = exportA()
        val before = recordValues()
        assertEquals(
            mapOf(
                "plant" to listOf("몬스테라 | 거실"),
                "schedule" to listOf("3 | $NEXT_DUE"),
                "watering" to listOf("$NOW | $TODAY | Asia/Seoul | $TODAY | $NEXT_DUE"),
                "growth" to listOf("$TODAY | 새 잎 | $NOW"),
                "photo" to listOf("image/png | ${png.size} | $NOW"),
            ),
            before,
        )
        assertArrayEquals(png, photoFile().readBytes())

        reinstall()
        compose.openBackup()
        compose.awaitTag("account-needed")
        compose.onNodeWithTag("restore").assertDoesNotExist()
        compose.tap("back")
        signIn(EMAIL_A)
        assertPlantsShown()

        compose.openBackup()
        compose.tap("restore")
        compose.awaitText("restore-note", NOTE_RESTORE)
        compose.tap("restore-dismiss")
        compose.awaitGone("restore-note")
        assertEquals("no picker without a yes", 0, opener.launches.size)
        restore(export, RESTORED)
        val intent = opener.launches.single()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertEquals(
            listOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
            intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList(),
        )
        assertEquals(1, saver.launches.size)

        compose.tap("back")
        assertPlantsShown(1)
        compose.openPlant(1)
        compose.awaitText("detail-name", "몬스테라")
        compose.awaitText("detail-location", "거실")
        compose.awaitText("detail-next-due", "다음 물주기 1월 15일 · 3일 뒤")
        compose.openHistory()
        compose.tap("history-kind-watering")
        compose.awaitText("history-0", "1월 12일 (화)")
        compose.awaitText("history-0", "물 줌")
        compose.onNodeWithTag("history-1").assertDoesNotExist()
        compose.tap("back")
        compose.node("growth-0").assertTextContains("1월 12일 · 사진 1장").assertTextContains("새 잎")
        compose.waitUntil(10_000) { compose.isShown("growth-photo-0") || compose.isShown("growth-photo-0-missing") }
        compose.onNodeWithTag("growth-photo-0-missing", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("growth-photo-0", useUnmergedTree = true).assertExists()

        assertEquals(before, recordValues())
        assertArrayEquals(png, photoFile().readBytes())
        assertEquals(listOf(USER_A), rows("SELECT user_id FROM plants"))
        // The plant, its schedule, the watering, the growth note and the photo wait to be sent.
        assertEquals(5, countRows(context, "SELECT COUNT(*) FROM sync_queue WHERE user_id = '$USER_A'"))
        val once = counts()
        assertEquals(mapOf("plants" to 1, "watering_schedules" to 1, "watering_events" to 1, "growth_records" to 1, "growth_photos" to 1, "sync_rows" to 5, "sync_queue" to 5), once)

        compose.tap("back")
        compose.openBackup()
        restore(export, NOTHING_NEW)
        assertEquals(once, counts())
        assertEquals(5, countRows(context, "SELECT COUNT(*) FROM sync_queue WHERE user_id = '$USER_A'"))
        assertEquals(before, recordValues())
        compose.tap("back")
        assertPlantsShown(1)
    }

    @Test
    fun anotherAccountsFileIsRefusedAndNothingIsRestored() {
        val export = exportA()
        reinstall()
        signIn(EMAIL_B)
        compose.openBackup()
        restore(export, OTHER_ACCOUNT)
        assertNothingRestored()
    }

    @Test
    fun aDamagedFileOrAnotherVersionIsRefusedAndNothingIsRestored() {
        val export = exportA()
        val zip = bytesOf(export)
        val changedData = newDownload(rebuilt(zip, "data.json") { bytes -> bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() } })
        val cutInHalf = newDownload(zip.copyOf(zip.size / 2))
        val version2 = newDownload(rebuilt(zip, "manifest.json") { JSONObject(it.decodeToString()).put("format_version", 2).toString().encodeToByteArray() })

        reinstall()
        signIn(EMAIL_A)
        for ((source, result) in listOf(
            changedData to DAMAGED,
            cutInHalf to DAMAGED,
            version2 to ("이 버전에서는 열 수 없어요" to "이 버전의 잎담에서는 파일을 읽을 수 없어요. 아무것도 복원하지 않았어요. 앱을 업데이트한 뒤 다시 시도해 주세요."),
        )) {
            compose.openBackup()
            restore(source, result)
            assertNothingRestored()
        }

        compose.openBackup()
        restore(export, RESTORED)
        compose.tap("back")
        assertPlantsShown(1)
    }

    /**
     * A file whose entries are all there but whose end is gone or changed (the ZIP's directory and end
     * record): a reader going front to back sees nothing wrong with it. The device already holds
     * other records, a photo and changes waiting to be sent, and none of them may move.
     */
    @Test
    fun aFileWithItsEndCutOffOrChangedIsRefusedAndWhatTheDeviceHoldsStays() {
        val export = exportA()
        val zip = bytesOf(export)
        val end = zip.size - 22 // the end record of a ZIP with no comment
        assertEquals(listOf(0x50, 0x4b, 0x05, 0x06), (0..3).map { zip[end + it].toInt() and 0xff })
        val directory = (0..3).sumOf { (zip[end + 16 + it].toInt() and 0xff) shl (8 * it) }
        assertEquals(entriesOf(zip).map { it.first }, entriesOf(zip.copyOf(directory)).map { it.first })
        val cut = listOf(
            zip.copyOf(end),
            zip.copyOf(directory),
            zip.copyOf(zip.size - 1),
            zip.copyOf().also { it[directory] = (it[directory].toInt() xor 1).toByte() },
        ).map { newDownload(it) }

        reinstall()
        signIn(EMAIL_A)
        makeRecords("스투키", "b")
        fun held(): Map<String, List<String>> = LOCAL_TABLES.associateWith { rows("SELECT * FROM $it").sorted() } +
            ("photo files" to keptPhotos.listFiles().orEmpty().map { "${it.name} ${sha256Hex(it.readBytes())}" }.sorted())
        val before = held()
        assertEquals(listOf("스투키 | 거실"), rows("SELECT name, location FROM plants"))
        assertEquals(listOf("p-b ${sha256Hex(png)}"), before.getValue("photo files"))
        assertEquals(5, before.getValue("sync_queue").size)

        for (source in cut) {
            compose.openBackup()
            restore(source, DAMAGED)
            assertEquals(before, held())
            assertEquals(emptyList<String>(), context.cacheDir.walkTopDown().filter { it.isFile && it.extension == "zip" }.map { it.name }.toList())
            compose.tap("back")
            assertPlantsShown(1)
        }

        compose.openBackup()
        restore(export, RESTORED)
        assertEquals(emptyList<String>(), context.cacheDir.walkTopDown().filter { it.isFile && it.extension == "zip" }.map { it.name }.toList())
        compose.tap("back")
        assertPlantsShown(1, 2)
        assertEquals(listOf("스투키 | 거실", "몬스테라 | 거실"), rows("SELECT name, location FROM plants ORDER BY id"))
    }

    @Test
    fun cancelingThePickerRestoresNothing() {
        launch()
        signIn(EMAIL_A)
        opener.answer = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        compose.openBackup()
        compose.askRestore()
        compose.waitUntil(5_000) { opener.launches.size == 1 }
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
        assertEquals(1, opener.launches.size)
        compose.onNodeWithTag("account-message").assertDoesNotExist()
        compose.onNodeWithTag("restore").assertIsEnabled()
        assertEquals(0, countRows(context, "SELECT COUNT(*) FROM plants"))
        compose.tap("back")
        assertPlantsShown()
    }
}
