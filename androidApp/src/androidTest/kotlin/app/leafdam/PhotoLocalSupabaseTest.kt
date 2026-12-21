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
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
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
import app.leafdam.data.GrowthRepository
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.buildLeafdamDatabase
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Growth photos end to end on the local Supabase (docs/photo-storage.md). Device X is the app on
 * the emulator: a note with a photo is saved while every photo upload drops on the way (the
 * request never reaches Storage), so the note's text reaches the server and the photo says
 * "업로드 실패" and is retried by itself; once uploads go through, "사진 다시 올리기" puts it up as
 * one object with its metadata. Device Y, a second client inside the test with an empty Room file
 * and empty photo files, signs in and gets the note and the same photo bytes back through a
 * 5-minute signed URL. Account B gets neither a link to nor the bytes of A's photo. Needs server
 * settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class PhotoLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFiles = listOf("photo-e2e-device-y.db", "photo-e2e-device-z.db").map { context.getDatabasePath(it) }
    private val devices = mutableListOf<Device>()
    private val insertedImages = mutableListOf<Uri>()

    /** While true, each photo upload of the app fails before it reaches Storage (a connection that drops). */
    @Volatile
    private var dropUploads = false
    private val droppedUploads = AtomicInteger()
    private val reachedUploads = AtomicInteger()

    private val engine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                val upload = request.method == "POST" && request.url.encodedPath.startsWith("/storage/v1/object/growth-photos/")
                if (upload && dropUploads) {
                    droppedUploads.incrementAndGet()
                    throw IOException("connection dropped during the upload")
                }
                chain.proceed(request).also { if (upload) reachedUploads.incrementAndGet() }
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

    /** Another device: its own Room file, photo files, session and change queue. */
    private inner class Device(file: File) {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, file.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-${file.nameWithoutExtension}").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }

        init {
            devices += this
        }

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        fun keptFiles(): List<File> = File(home, "files/growth-photos").listFiles()?.toList().orEmpty()

        fun close() {
            db.close()
            runBlocking { accounts.close() }
            home.deleteRecursively()
        }
    }

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        airplaneMode(false)
        wipe()
        instrumentation.addMonitor(picker)
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = engine
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(picker)
        scenario?.close()
        devices.forEach { it.close() }
        insertedImages.forEach { context.contentResolver.delete(it, null, null) }
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        deviceFiles.forEach { context.deleteDatabase(it.absolutePath) }
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        File(context.filesDir, "growth-photos").deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    private fun airplaneMode(on: Boolean) {
        val fd = instrumentation.uiAutomation.executeShellCommand("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val deadline = System.currentTimeMillis() + 60_000
        while ((connectivity.activeNetwork != null) == on && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertEquals("airplane mode ${if (on) "on" else "off"}", !on, connectivity.activeNetwork != null)
    }

    private fun insertImage(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-e2e-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        insertedImages += uri
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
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
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitNoTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun texts(tag: String): List<String> =
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
        }

    private fun awaitText(tag: String, expected: String, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { texts(tag).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag)}", e)
        }
    }

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val id = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        return Triple(email, token, id)
    }

    /** The object's bytes as [token]'s session reads them, or the HTTP status and the body's statusCode when refused. */
    private fun objectBytes(path: String, token: String): Pair<Int, ByteArray> {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/authenticated/growth-photos/$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        val status = connection.responseCode
        val body = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        connection.disconnect()
        return status to body
    }

    private fun storageCode(body: String): String? = runCatching { JSONObject(body).optString("statusCode") }.getOrNull()

    @Test
    fun aFailedPhotoUploadKeepsTheTextIsRetriedAndANewDeviceGetsThePhotoBack() {
        val (email, token, userA) = newAccount("photo-a")

        // Device X, the app: a plant, then a note with a photo saved while uploads drop.
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userA) }
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        awaitNoTag("sync-detail-plant", 60_000)
        dropUploads = true
        tap("add-growth")
        type("growth-memo", "새 잎")
        picker.answer = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(insertImage()))
        tap("pick-photo")
        awaitTag("growth-form-photo")
        tap("save")
        awaitTag("growth-photo-0")

        // P-1: the text reached the server; the photo did not, and says so, with a way to try again.
        awaitText("photo-sync-0", "업로드 실패 · 연결되면 자동으로 다시 올려요", 60_000)
        awaitNoTag("sync-growth-0", 60_000)
        val beforeRetry = LocalSupabase.ownRows(token)
        assertEquals("새 잎", beforeRetry.getJSONArray("growth_records").getJSONObject(0).getString("memo"))
        assertEquals("no photo metadata without its object", 0, beforeRetry.getJSONArray("growth_photos").length())
        assertEquals(0, reachedUploads.get())
        // Retried by itself after the wait; it drops again.
        compose.waitUntil(60_000) { droppedUploads.get() >= 2 }
        awaitTag("retry-photo-0")

        // The connection carries uploads again: the user asks, and it goes up once.
        dropUploads = false
        tap("retry-photo-0")
        awaitNoTag("photo-sync-0", 60_000)
        awaitNoTag("retry-photo-0")
        val kept = File(context.filesDir, "growth-photos").listFiles()!!.single().readBytes()
        val photo = LocalSupabase.ownRows(token).getJSONArray("growth_photos").getJSONObject(0)
        val objectPath = photo.getString("object_path")
        assertEquals("uploaded", photo.getString("upload_state"))
        assertEquals("$userA/${photo.getString("id")}", objectPath)
        assertEquals(kept.size.toLong(), photo.getLong("byte_size"))
        assertEquals(1, LocalSupabase.ownRows(token).getJSONArray("growth_photos").length())
        assertEquals("one upload reached Storage", 1, reachedUploads.get())
        val (status, onServer) = objectBytes(objectPath, token)
        assertEquals(200, status)
        assertArrayEquals("the object is the kept copy, byte for byte", kept, onServer)

        runBlocking {
            // Device Y: an empty device signs in as A and gets the note and its photo back.
            val y = Device(deviceFiles[0])
            y.signIn(email, userA)
            assertEquals(3, checkNotNull(y.queue.pull(userA)).written)
            val note = GrowthRepository(y.db).recordsFor(PlantRepository(y.db).getAll().single().id).single()
            assertEquals("새 잎", note.memo)
            val restored = checkNotNull(note.photo)
            assertNull("metadata first, file not yet", y.photos.load(restored.id))
            assertEquals(1, y.queue.fetchPhotos(userA))
            assertArrayEquals(kept, y.photos.read(restored.id))
            assertNotNull("a real image again", y.photos.load(restored.id))
            assertEquals(0, y.queue.fetchPhotos(userA))
            assertEquals("nothing goes back", 0, y.queue.count(userA))

            // Account B: no link to A's photo, no bytes, and nothing of A's comes down.
            val (emailB, tokenB, userB) = newAccount("photo-b")
            val (signStatus, signBody) = LocalSupabase.http(
                "POST", "${LocalSupabase.api}/storage/v1/object/sign/growth-photos/$objectPath", """{"expiresIn":300}""", bearer = tokenB,
            )
            assertEquals(signBody, 400, signStatus)
            assertEquals("refused like a missing key", "404", storageCode(signBody))
            val (readStatus, readBody) = objectBytes(objectPath, tokenB)
            assertEquals(400, readStatus)
            assertTrue(!readBody.contentEquals(kept))
            val z = Device(deviceFiles[1])
            z.signIn(emailB, userB)
            assertEquals(0, checkNotNull(z.queue.pull(userB)).written)
            assertEquals(0, z.queue.fetchPhotos(userB))
            assertEquals("A's photos need A's session", 0, z.queue.fetchPhotos(userA))
            assertTrue(z.keptFiles().isEmpty())
        }
        // A's photo is still one object, unchanged.
        assertArrayEquals(kept, objectBytes(objectPath, token).second)
    }
}
