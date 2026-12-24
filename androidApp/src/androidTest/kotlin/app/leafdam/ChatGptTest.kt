package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.chatgpt.CHATGPT_STORE_DIR
import app.leafdam.chatgpt.Connection
import app.leafdam.chatgpt.Endpoints
import app.leafdam.chatgpt.Problem
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.fake.FakeOpenAi
import app.leafdam.fake.Mode
import app.leafdam.fake.segments
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Stands in for the browser and the photo picker: the app's real launches are caught here. A sign-in page is followed
 * on its own thread, redirects included, as a browser would do it; with [holding] it stays open until [finish].
 */
class FakeBrowser(private val server: String) : Instrumentation.ActivityMonitor() {
    val opened = CopyOnWriteArrayList<String>()

    @Volatile
    var holding = false

    @Volatile
    var picked: Uri? = null

    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
        if (intent.action in setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(checkNotNull(picked) { "no photo to pick" }))
        }
        val address = intent.dataString?.takeIf { it.startsWith("http") } ?: return null
        opened += address
        if (address.startsWith(server) && !holding) finish()
        return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
    }

    fun finish() {
        val address = opened.last()
        thread { runCatching { (URI(address).toURL().openConnection() as HttpURLConnection).responseCode } }
    }
}

/** The whole feature on a device, against the fake OpenAI server in this process (docs/chatgpt-symptom.md). */
class ChatGptTest {
    @get:Rule
    val compose = createEmptyComposeRule() // v2: the older rule recomposes on the thread that finished some work, which fails under load

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val fake = FakeOpenAi()
    private val browser = FakeBrowser(fake.url)
    private val savedServers = LeafdamEnvironment.openAi
    private val images = mutableListOf<Uri>()
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.openAi = Endpoints.fake(fake.url)
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
        instrumentation.addMonitor(browser)
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(browser)
        scenario?.close()
        wipe()
        LeafdamEnvironment.openAi = savedServers
        LeafdamEnvironment.clock = AppClock.System
        images.forEach { context.contentResolver.delete(it, null, null) }
        fake.close()
    }

    private fun wipe() {
        LeafdamEnvironment.closeChatGpts()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        for (dir in listOf(CHATGPT_STORE_DIR, "growth-photos")) File(context.filesDir, dir).deleteRecursively()
        File(context.cacheDir, "growth-photo-staging").deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** What a new process finds: everything in memory is gone, and the files are as they were at that moment. */
    private fun die() {
        val files = File(context.filesDir, CHATGPT_STORE_DIR)
        val atDeath = File(context.cacheDir, "chatgpt-at-death").also { it.deleteRecursively() }
        files.copyRecursively(atDeath)
        scenario?.close()
        // Unlike a killed process, this one still tidies up after its running sign-in; wait for that, then undo it.
        LeafdamEnvironment.closeChatGpts()
        LeafdamEnvironment.closeDatabase()
        compose.waitUntil(10_000) { files.walkTopDown().none { "pending" in it.name } }
        files.deleteRecursively()
        atDeath.copyRecursively(files)
        atDeath.deleteRecursively()
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun awaitTag(tag: String) = compose.waitUntil("a node tagged '$tag'", 30_000) { shown(tag) }

    private fun tap(tag: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun textOf(tag: String): String {
        awaitTag(tag)
        return compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.joinToString("")
    }

    private fun openSymptom() {
        launch()
        tap("add-plant")
        awaitTag("plant-name")
        compose.onNodeWithTag("plant-name").performTextInput("몬스테라")
        tap("save")
        tap("plant-item-1")
        tap("open-symptom")
    }

    private fun connect() {
        tap("symptom-connect")
        tap("chatgpt-sign-in")
        tap("chatgpt-welcome-ok")
        tap("back")
    }

    /** A drawn leaf with a place, a time and a phone in its EXIF data. */
    private fun leaf(name: String): ByteArray {
        val file = File(context.cacheDir, name)
        val bitmap = Bitmap.createBitmap(2400, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 180, 40)) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_MODEL, "SecretPhone")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2027:01:05 10:00:00")
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "37/1,33/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            saveAttributes()
        }
        return file.readBytes().also { file.delete() }
    }

    private fun insertImage(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leaf-${System.nanoTime()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write(leaf("picked.jpg")) }
        return uri.also { images += it }
    }

    private fun addGrowthPhoto() = runBlocking {
        val now = LeafdamEnvironment.clock.nowMillis()
        val bytes = leaf("growth.jpg")
        assertTrue(AndroidGrowthPhotos(context).store("p-old", bytes))
        val photo = GrowthPhoto("p-old", "content://media/external/images/media/1", "image/jpeg", bytes.size.toLong(), now)
        GrowthRepository(LeafdamEnvironment.database(context)).save("g-old", 1, LocalDate.parse("2027-01-03").toEpochDays(), "아래 잎이 노래짐", photo, now)
    }

    private fun pickPhotos(count: Int) {
        browser.picked = insertImage()
        repeat(count) { index ->
            tap("symptom-add-photo")
            awaitTag("symptom-photo-$index")
        }
    }

    /** The files that hold the guest's tokens. */
    private fun sessionFiles() = File(context.filesDir, "$CHATGPT_STORE_DIR/guest").listFiles().orEmpty().filter { "session" in it.name }

    private fun copiedReport(): String {
        tap("chatgpt-copy-report")
        awaitTag("chatgpt-copied")
        var report = ""
        scenario!!.onActivity { report = it.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString() }
        return report
    }

    /** Every text on the screen, also what is scrolled out of sight. */
    private fun screenText() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
        .joinToString("\n") { it.config[SemanticsProperties.Text].joinToString("") }

    private fun send() {
        tap("symptom-review")
        tap("symptom-send")
    }

    private fun assertNoMetadata(jpeg: ByteArray) {
        assertEquals(emptyList<String>(), segments(jpeg))
        assertFalse("SecretPhone" in String(jpeg, Charsets.ISO_8859_1))
        val size = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals("upright and small", 853 to 1280, size.width to size.height)
    }

    /** Every secret the fake server saw or gave out, searched in the log and in every file of the app. */
    private fun assertNoSecretLeft() {
        assertTrue("the server knows ${fake.secrets.size} secrets", fake.secrets.size >= 7)
        val log = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("logcat -d")).use { it.readBytes() }
        assertTrue(log.isNotEmpty())
        val places = context.dataDir.walkTopDown().filter { it.isFile && it.canRead() }.associate { it.path to it.readBytes() } + ("logcat" to log)
        for ((place, bytes) in places) {
            val text = String(bytes, Charsets.ISO_8859_1)
            for (secret in fake.secrets) assertFalse("a secret in $place", secret in text)
        }
    }

    @Test
    fun withoutAConnectionTheScreenExplainsAndNothingIsRequested() {
        openSymptom()
        awaitTag("symptom-not-connected")
        assertFalse(shown("symptom-add-photo"))
        tap("symptom-connect")
        awaitTag("chatgpt-sign-in")
        assertEquals(0, fake.requests.size)
        assertEquals(0, browser.opened.size)
    }

    @Test
    fun fivePhotosWithRecordsAreAskedComparedSavedAndReported() {
        openSymptom()
        addGrowthPhoto()
        connect()
        pickPhotos(4)
        tap("symptom-growth-photos")
        tap("symptom-use-p-old")
        awaitTag("symptom-photo-4")
        assertFalse("no sixth photo", shown("symptom-add-photo"))
        compose.onNodeWithTag("symptom-light").performScrollTo().performTextInput("남향 창가")
        compose.onNodeWithTag("symptom-soil").performScrollTo().performTextInput("비밀 흙")

        tap("symptom-review")
        tap("symptom-off-soil")
        awaitTag("symptom-on-soil")
        assertEquals("nothing goes out before the consent", 0, fake.questions.size)
        tap("symptom-send")
        assertEquals("문제가 의심돼요", textOf("symptom-answer-0"))

        val sent = fake.questions.single()
        assertEquals("false" to "true", sent.json["store"].toString() to sent.json["stream"].toString())
        assertEquals(5, sent.images.size)
        sent.images.forEach(::assertNoMetadata)
        val told = sent.texts.joinToString()
        for (expected in listOf("몬스테라", "남향 창가", "아래 잎이 노래짐", "2027-01-05", "2027-01-03")) assertTrue(expected, expected in told)
        assertFalse("비밀 흙" in told)

        tap("symptom-compare")
        awaitTag("symptom-photos-only")
        assertEquals(1, fake.questions.size)
        tap("symptom-send")
        awaitTag("symptom-answer-1")
        assertEquals(sent.images.map { it.toList() }, fake.questions[1].images.map { it.toList() })
        assertFalse("몬스테라" in fake.questions[1].texts.joinToString())

        tap("symptom-save-0")
        awaitTag("symptom-saved-0")
        val saved = runBlocking { GrowthRepository(LeafdamEnvironment.database(context)).recordsFor(1) }
        assertEquals(2, saved.size)
        val record = saved.first { it.id != "g-old" }
        assertTrue(record.memo, record.memo.startsWith("[AI 참고, 진단 아님]"))
        assertNoMetadata(runBlocking { AndroidGrowthPhotos(context).read(record.photo!!.id) }!!)

        val report = copiedReport()
        for (expected in listOf("Android", "fake-plant-1", "사진과 기록", "사진만", "과습", "합계 1555")) assertTrue(expected, expected in report)
        for (secret in fake.secrets + FakeOpenAi.EMAIL + "아래 잎이 노래짐") assertFalse(secret in report)
        assertNoSecretLeft()
    }

    @Test
    fun turningThePhoneKeepsThePhotosAndTheAnswer() {
        openSymptom()
        connect()
        pickPhotos(1)
        scenario!!.recreate()
        awaitTag("symptom-photo-0")
        send()
        awaitTag("symptom-answer-0")
        scenario!!.recreate()
        awaitTag("symptom-answer-0")
        assertEquals(1, fake.questions.size)
    }

    @Test
    fun refusalsAreShownInWordsAndTheConnectionStays() {
        openSymptom()
        connect()
        pickPhotos(1)
        fake.mode = Mode.USAGE_LIMIT
        send()
        assertTrue("한도" in textOf("symptom-problem-0"))
        awaitTag("chatgpt-usage")
        for ((mode, expected) in listOf(Mode.CUT_STREAM to "끊", Mode.FAILED_MID_STREAM to "")) {
            fake.mode = mode
            tap("symptom-again-0")
            tap("symptom-send")
            awaitTag("symptom-problem-0")
            assertTrue(expected in textOf("symptom-problem-0"))
            assertFalse("no partial answer", shown("symptom-answer-0"))
        }
        fake.mode = Mode.REVOKED
        tap("symptom-again-0")
        tap("symptom-send")
        tap("symptom-connect")
        awaitTag("chatgpt-sign-in")
        awaitTag("chatgpt-problem")
    }

    @Test
    fun decliningIsItsOwnStateAndCanBeUndone() {
        fake.mode = Mode.DECLINE
        openSymptom()
        tap("symptom-connect")
        tap("chatgpt-sign-in")
        awaitTag("chatgpt-declined")
        fake.mode = Mode.NORMAL
        tap("chatgpt-allow-plan")
        awaitTag("chatgpt-welcome")
    }

    @Test
    fun aResultWithAWrongStateNonceOrSignatureStoresNothing() {
        openSymptom()
        tap("symptom-connect")
        awaitTag("chatgpt-sign-in")
        val chatGpt = LeafdamEnvironment.chatGpts(context).of(Partition.Guest)
        for ((mode, code) in listOf(Mode.WRONG_STATE to "state", Mode.WRONG_NONCE to "id_token_nonce", Mode.BAD_SIGNATURE to "id_token_signature")) {
            fake.mode = mode
            tap("chatgpt-sign-in")
            // The last attempt's words stay until this one ends, so wait for this one's code.
            compose.waitUntil("$mode ends with $code", 30_000) {
                shown("chatgpt-problem-code") && textOf("chatgpt-problem-code") == "오류 코드: $code"
            }
            assertEquals("$mode", Problem.SIGN_IN_UNSAFE.title, textOf("chatgpt-problem"))
            assertTrue("$mode", chatGpt.connection.value is Connection.NotConnected)
            assertEquals("$mode", emptyList<File>(), sessionFiles())
            // A wrong state ends it before the code is exchanged; the other two are found in the answer to that.
            if (mode == Mode.WRONG_STATE) assertEquals(0, fake.to("/api/accounts/oauth/token").size)
        }
        assertEquals("no token was used", 0, fake.requests.count { it.path.startsWith("/v1/") })
        assertNoSecretLeft()

        fake.mode = Mode.NORMAL
        tap("chatgpt-sign-in")
        awaitTag("chatgpt-welcome")
        assertTrue(sessionFiles().isNotEmpty())
    }

    @Test
    fun aRefreshReplacesTheStoredTokensAndTheNewOnesAreUsedAfterARestart() {
        fake.accessSeconds = 60 // under the two minutes before which the app refreshes
        openSymptom()
        tap("symptom-connect")
        tap("chatgpt-sign-in")
        tap("chatgpt-welcome-ok")
        val before = sessionFiles().single().readBytes()
        assertEquals(0, fake.to("/v1/models").size)

        fake.accessSeconds = 3600
        tap("back") // the draft asks for the models, which needs a fresh token
        pickPhotos(1)
        compose.waitUntil(30_000) { fake.to("/v1/models").isNotEmpty() }
        val issued = fake.to("/api/accounts/oauth/token")
        assertEquals(listOf("authorization_code", "refresh_token"), issued.map { it.form["grant_type"] })
        assertFalse("the stored session was replaced", before.contentEquals(sessionFiles().single().readBytes()))

        die()
        launch()
        tap("plant-item-1")
        tap("open-symptom")
        pickPhotos(1)
        send()
        awaitTag("symptom-answer-0")
        // The server ended the first access and refresh token at the refresh, and takes only the new access token.
        assertEquals("the kept session needed no other refresh", 2, fake.to("/api/accounts/oauth/token").size)
        assertEquals(1, (fake.to("/v1/models") + fake.questions).map { it.headers["authorization"] }.toSet().size)

        // The new refresh token was kept, too: the next refresh is accepted with it.
        val old = issued.last().form.getValue("refresh_token")
        fake.endAccessTokens()
        tap("symptom-compare")
        tap("symptom-send")
        awaitTag("symptom-answer-1")
        val last = fake.to("/api/accounts/oauth/token").last().form
        assertEquals("refresh_token", last["grant_type"])
        assertFalse("the first refresh token is not used again", old == last["refresh_token"])
        assertNoSecretLeft()
    }

    @Test
    fun wordsOutsideTheAgreedAnswerAreNotShownCopiedOrSaved() {
        openSymptom()
        connect()
        pickPhotos(1)
        fake.mode = Mode.FREE_TEXT
        send()
        assertEquals(Problem.UNREADABLE_ANSWER.title, textOf("symptom-problem-0"))
        assertFalse(shown("symptom-answer-0") || shown("symptom-save-0"))
        assertFalse(FakeOpenAi.UNSAFE_WORDS in screenText())
        copiedReport().let { report ->
            assertTrue(report, "answer_format" in report)
            assertFalse(FakeOpenAi.UNSAFE_WORDS in report)
        }

        fake.mode = Mode.CERTAIN_WORDS
        tap("symptom-again-0")
        tap("symptom-send")
        assertEquals("아래 잎이 노랗게 보여요. (가능성으로 말하지 않아 숨김)", textOf("symptom-answer-0-summary"))
        awaitTag("symptom-answer-0-note-NOT_CAREFUL_HIDDEN")
        awaitTag("symptom-answer-0-note-PESTICIDE_HIDDEN")
        tap("symptom-save-0")
        awaitTag("symptom-saved-0")
        val saved = runBlocking { GrowthRepository(LeafdamEnvironment.database(context)).recordsFor(1) }.single().memo
        for (text in listOf(screenText(), copiedReport(), saved)) {
            assertTrue(text, "(가능성으로 말하지 않아 숨김)" in text)
            for (bad in listOf("확실해요", "이유는", "썩었습니다", "2ml")) assertFalse(text, bad in text)
            for (careful in listOf("아래 잎이 노랗게 보여요.", "가능한 원인 1", "과습", "흙이 젖어 있는지 만져 보세요.")) assertTrue(text, careful in text)
        }
    }

    @Test
    fun aResultThatArrivesWhileTheAppIsInTheBackgroundIsTaken() {
        browser.holding = true
        openSymptom()
        tap("symptom-connect")
        tap("chatgpt-sign-in")
        awaitTag("chatgpt-signing-in")
        compose.waitUntil(10_000) { browser.opened.isNotEmpty() }
        scenario!!.moveToState(Lifecycle.State.CREATED)
        browser.finish()
        val chatGpt = LeafdamEnvironment.chatGpts(context).of(Partition.Guest)
        runBlocking { withTimeout(30_000) { chatGpt.connection.first { it is Connection.Connected } } }
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        awaitTag("chatgpt-welcome")
    }

    @Test
    fun anAppThatDiedDuringASignInSaysThatItHasToBeRepeated() {
        browser.holding = true
        openSymptom()
        tap("symptom-connect")
        tap("chatgpt-sign-in")
        compose.waitUntil(30_000) { browser.opened.isNotEmpty() }
        die()
        browser.finish() // nobody listens any more
        launch()
        tap("plant-item-1")
        tap("open-symptom")
        tap("symptom-connect")
        awaitTag("chatgpt-problem")
        browser.holding = false
        tap("chatgpt-sign-in")
        awaitTag("chatgpt-welcome")
    }

    @Test
    fun aConnectionSurvivesARestartAndDisconnectingDeletesIt() {
        openSymptom()
        connect()
        die()
        launch()
        tap("plant-item-1")
        tap("open-symptom")
        awaitTag("symptom-add-photo")
        val chatGpt = LeafdamEnvironment.chatGpts(context).of(Partition.Guest)
        assertTrue(sessionFiles().isNotEmpty())
        runBlocking { chatGpt.disconnect() }
        awaitTag("symptom-not-connected")
        assertTrue(sessionFiles().isEmpty())
        assertEquals(1, fake.to("/api/accounts/oauth/revoke").size)
        assertNoSecretLeft()
    }

    @Test
    fun anotherOwnerNeitherSeesNorKeepsTheConnection() = runBlocking {
        launch()
        val all = LeafdamEnvironment.chatGpts(context)
        val first = all.of(Partition.Account("user-a"))
        first.connection.first { it != Connection.Loading }
        first.startSignIn()
        withTimeout(30_000) { first.connection.first { it is Connection.Connected } }
        for (other in listOf(Partition.Account("user-b"), Partition.Guest)) {
            assertEquals(Connection.NotConnected(registered = false), all.of(other).connection.first { it != Connection.Loading })
        }
        all.forget("user-a")
        assertEquals(Connection.NotConnected(registered = false), first.connection.value)
        val left = File(context.filesDir, CHATGPT_STORE_DIR).walkTopDown().filter { it.isFile }.map { it.parentFile!!.name }.toSet()
        assertEquals("only this phone's own number is left", setOf("device"), left)
        assertEquals(1, fake.to("/api/accounts/oauth/revoke").size)
    }
}
