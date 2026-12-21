package app.leafdam

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.schedule.recordedDateAt
import app.leafdam.ui.MESSAGE_EXPORT_FAILED
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream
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

/**
 * "기록 내보내기" on the account screen (docs/export-format.md) through the real activity and Room
 * file: the system "save as" picker is stubbed and answers with a real MediaStore download, a
 * cancel, or a target no provider serves; one test leaves the real picker open and presses its
 * save button. Two accounts share the device; the file must hold only the signed-in account's
 * records and photo. The account server is a fake that signs in a@ as A and b@ as B, and
 * [UnsentChanges.None] keeps anything from being sent.
 *
 * The rule is the v2 one: it continues the screen's coroutines on the main thread. The older rule
 * continues them on the worker thread that answered (the write, the sign-in) and can apply a frame
 * there, which Android refuses (CalledFromWrongThreadException) and which breaks the composition.
 */
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q) // MediaStore.Downloads
class AccountExportScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val saved = Triple(LeafdamEnvironment.serverConfig, LeafdamEnvironment.httpEngine, LeafdamEnvironment.unsentChanges)
    private val keptPhotos = File(context.filesDir, "growth-photos")
    private val targets = mutableListOf<Uri>()

    /** Stands in for the system "save as" picker; nothing else is intercepted. With no [answer] the real picker opens. */
    private class SaverStub : Instrumentation.ActivityMonitor() {
        @Volatile
        var answer: Instrumentation.ActivityResult? = null
        val launches = CopyOnWriteArrayList<Intent>()

        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
            launches += intent
            return answer
        }
    }

    private val saver = SaverStub()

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
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.unsentChanges = UnsentChanges.None // nothing waits and nothing is sent
        // 2027-01-12 08:00 in Seoul: the suggested file name carries that date.
        LeafdamEnvironment.clock = AppClock({ NOW }, { SEOUL })
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(saver)
        scenario?.close()
        wipe()
        targets.forEach { context.contentResolver.delete(it, null, null) }
        LeafdamEnvironment.serverConfig = saved.first
        LeafdamEnvironment.httpEngine = saved.second
        LeafdamEnvironment.unsentChanges = saved.third
        LeafdamEnvironment.clock = AppClock.System
    }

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

    private fun tap(tag: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun texts(tag: String): List<String> =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") }

    private fun awaitText(tag: String, expected: String) {
        try {
            compose.waitUntil(10_000) { expected in texts(tag) }
        } catch (e: Throwable) {
            throw AssertionError("'$tag' never showed \"$expected\"; found ${texts(tag)}", e)
        }
    }

    private fun activePartition(): Partition = runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

    /** From home: signs in and waits until the device shows that account's partition. */
    private fun signIn(email: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", "local-only-pw")
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        val userId = mapOf(EMAIL_A to USER_A, EMAIL_B to USER_B).getValue(email)
        compose.waitUntil(10_000) { activePartition() == Partition.Account(userId) }
    }

    /** From home: signs out and goes back to home. */
    private fun signOut() {
        tap("open-account")
        tap("sign-out")
        awaitText("account-message", MESSAGE_SIGNED_OUT)
        tap("back")
        awaitTag("add-plant")
    }

    /** Waits until home has loaded and shows exactly these plants (by id). */
    private fun assertHomeShows(vararg plantIds: Long) {
        fun shown() = (1L..3L).filter { compose.onAllNodesWithTag("plant-item-$it").fetchSemanticsNodes().isNotEmpty() }.toSet()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-plant").fetchSemanticsNodes().isNotEmpty() && shown() == plantIds.toSet() }
        compose.waitForIdle()
        assertEquals(plantIds.toSet(), shown())
    }

    /** A plant of the account shown now, a watering, and a growth record whose photo file holds [photoBytes]. */
    private fun makeRecords(plantName: String, key: String, photoBytes: ByteArray?) = runBlocking {
        val database = LeafdamEnvironment.database(context)
        val plant = PlantRepository(database).add(plantName)
        assertTrue(WateringRepository(database).record(WateringEvent("w-$key", plant.id, WateringEventKind.COMPLETED, NOW, recordedDateAt(NOW, SEOUL))))
        val photo = photoBytes?.let { GrowthPhoto("p-$key", "content://media/external/images/media/1", "image/png", it.size.toLong(), NOW) }
        val day = LocalDate.parse("2027-01-12").toEpochDays()
        assertTrue(GrowthRepository(database).save("g-$key", plant.id, day, "새 잎", photo, NOW) is GrowthSaveResult.Saved)
        if (photoBytes != null) assertTrue(AndroidGrowthPhotos(context).store("p-$key", photoBytes))
    }

    /** A new, empty download the app may write, as the picker would hand out. */
    private fun newTarget(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "leafdam-export-test-${System.nanoTime()}.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        return checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { targets += it }
    }

    private fun answer(uri: Uri) {
        saver.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun ByteArray.containsBytes(part: ByteArray): Boolean =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    private fun readZip(uri: Uri): List<Pair<String, ByteArray>> =
        ZipInputStream(checkNotNull(context.contentResolver.openInputStream(uri))).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name to zip.readBytes() }.toList()
        }

    @Test
    fun theSignedInAccountSavesOnlyItsOwnRecordsWhereThePickerSays() {
        val photoA = ByteArray(48) { (it * 3 + 1).toByte() }
        val photoB = ByteArray(48) { (250 - it * 5).toByte() }
        launch()
        tap("open-account")
        awaitTag("sign-in")
        compose.onNodeWithTag("export").assertDoesNotExist()
        tap("back")

        signIn(EMAIL_A)
        makeRecords("몬스테라", "a", photoA)
        signOut()
        signIn(EMAIL_B)
        makeRecords("스투키", "b", photoB)
        signOut()
        signIn(EMAIL_A)
        assertHomeShows(1)

        val target = newTarget()
        answer(target)
        tap("open-account")
        tap("export")
        awaitText("account-message", "기록을 내보냈어요. 식물 1개, 사진 1장.")
        assertEquals(1, saver.launches.size)
        val intent = saver.launches.single()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("application/zip", intent.type)
        assertEquals("leafdam-export-2027-01-12.zip", intent.getStringExtra(Intent.EXTRA_TITLE))

        val entries = readZip(target)
        val names = entries.map { it.first }
        assertEquals(3, names.size)
        assertEquals("data.json", names[0])
        assertTrue(names[1], Regex("photos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png").matches(names[1]))
        assertEquals("manifest.json", names[2])
        val bytes = entries.toMap()
        assertArrayEquals(photoA, bytes.getValue(names[1]))
        val data = bytes.getValue("data.json").decodeToString()
        assertTrue("몬스테라" in data)
        assertFalse("스투키" in data)
        assertFalse(USER_A in data)
        assertFalse(USER_B in data)
        entries.forEach { (name, content) -> assertFalse("$name holds B's photo", content.containsBytes(photoB)) }
        val manifest = JSONObject(bytes.getValue("manifest.json").decodeToString())
        assertEquals(1, manifest.getInt("format_version"))
        assertEquals(sha256("leafdam-account:$USER_A".toByteArray()), manifest.getString("account_hash"))
        val files = manifest.getJSONArray("files")
        assertEquals(listOf("data.json", names[1]), (0 until files.length()).map { files.getJSONObject(it).getString("path") })
        for (i in 0 until files.length()) {
            val file = files.getJSONObject(i)
            val content = bytes.getValue(file.getString("path"))
            assertEquals(sha256(content), file.getString("sha256"))
            assertEquals(content.size.toLong(), file.getLong("byte_size"))
        }

        tap("back")
        assertHomeShows(1)
    }

    @Test
    fun cancelingThePickerWritesNothingAndSaysNothing() {
        launch()
        signIn(EMAIL_A)
        makeRecords("몬스테라", "a", photoBytes = null)
        saver.answer = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        tap("open-account")
        tap("export")
        compose.waitUntil(5_000) { saver.launches.size == 1 }
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
        assertEquals(1, saver.launches.size)
        compose.onNodeWithTag("account-message").assertDoesNotExist()
        compose.onNodeWithTag("export").assertIsEnabled()
    }

    @Test
    fun aTargetThatCannotBeWrittenSaysSoAndKeepsTheRecords() {
        launch()
        signIn(EMAIL_A)
        makeRecords("몬스테라", "a", photoBytes = null)
        answer(Uri.parse("content://app.leafdam.test.missing/export.zip"))
        tap("open-account")
        tap("export")
        awaitText("account-message", MESSAGE_EXPORT_FAILED)
        assertEquals(1, saver.launches.size)
        tap("back")
        assertHomeShows(1)
    }

    private fun shell(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    /** Presses the system picker's save button (DocumentsUI, `android:id/button1`), as the user does after choosing where. */
    private fun saveInTheSystemPicker() {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val save = root?.takeIf { it.packageName != context.packageName }
                ?.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull { it.isEnabled }
            if (save != null) {
                assertTrue("pressing the picker's save button", save.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return
            }
            Thread.sleep(200)
        }
        throw AssertionError("no save button in the system picker; active window: ${automation.rootInActiveWindow?.packageName}")
    }

    @Test
    fun theRealSystemPickerSavesTheFileWhereTheUserSays() {
        val saved = "/sdcard/Download/leafdam-export-2027-01-12.zip"
        shell("rm -f $saved")
        try {
            launch()
            signIn(EMAIL_A)
            makeRecords("몬스테라", "a", photoBytes = null)
            tap("open-account")
            tap("export") // no answer set: the real picker opens, in Downloads, with the suggested name
            saveInTheSystemPicker()
            awaitText("account-message", "기록을 내보냈어요. 식물 1개, 사진 0장.")

            val entries = ZipInputStream(shell("cat $saved").inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.map { it.name to zip.readBytes() }.toList()
            }
            assertEquals(listOf("data.json", "manifest.json"), entries.map { it.first })
            assertTrue("몬스테라" in entries[0].second.decodeToString())
            val listed = JSONObject(entries[1].second.decodeToString()).getJSONArray("files").getJSONObject(0)
            assertEquals(sha256(entries[0].second), listed.getString("sha256"))
        } finally {
            shell("rm -f $saved")
        }
    }
}
