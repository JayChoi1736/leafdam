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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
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
import app.leafdam.fake.ODD_ANSWERS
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
import kotlinx.serialization.json.JsonPrimitive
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

private const val ASKED = "아래 잎이 왜 노래졌나요?\n물을 줄일까요?"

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

    /** A paused activity shows nothing: it pauses for a moment when the app brings itself back from the browser. */
    private fun shown(tag: String) =
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun awaitTag(tag: String) = compose.waitUntil("a node tagged '$tag'", 30_000) { shown(tag) }

    private fun tap(tag: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    /** Writes and closes the keyboard, which could otherwise slide over a button between the scroll and the tap. */
    private fun type(tag: String, text: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
        val keyboard = WindowInsetsCompat.Type.ime()
        scenario!!.onActivity { WindowCompat.getInsetsController(it.window, it.window.decorView).hide(keyboard) }
        compose.waitUntil("the keyboard is closed", 10_000) {
            var open = true
            scenario!!.onActivity { open = ViewCompat.getRootWindowInsets(it.window.decorView)!!.isVisible(keyboard) }
            !open
        }
    }

    private fun textOf(tag: String): String {
        awaitTag(tag)
        return compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.joinToString("")
    }

    private fun openSymptom() {
        launch()
        tap("add-plant")
        type("plant-name", "몬스테라")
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

    private fun write(question: String) = type("symptom-question", question)

    private fun growthRecords() = runBlocking { GrowthRepository(LeafdamEnvironment.database(context)).recordsFor(1) }

    private fun send() {
        // The model list may still be on its way; the button waits for it.
        compose.waitUntil("a question ready to review", 30_000) { runCatching { compose.onNodeWithTag("symptom-review").assertIsEnabled() }.isSuccess }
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
    fun aQuestionWithFivePhotosAndRecordsIsAskedSavedAndReported() {
        openSymptom()
        addGrowthPhoto()
        connect()
        pickPhotos(4)
        tap("symptom-growth-photos")
        tap("symptom-use-p-old")
        awaitTag("symptom-photo-4")
        assertFalse("no sixth photo", shown("symptom-add-photo"))
        write(ASKED)
        type("symptom-light", "남향 창가")
        type("symptom-soil", "비밀 흙")

        tap("symptom-review")
        assertEquals("the question is the first thing listed", ASKED, textOf("symptom-send-0"))
        compose.onNodeWithTag("symptom-send-0").assertIsDisplayed() // without scrolling back up from the button
        tap("symptom-off-soil")
        awaitTag("symptom-on-soil")
        screenText().let { listed ->
            assertTrue(listed, "식물 이름 빼기" in listed)
            assertFalse("the question has no switch", "궁금한 점 빼기" in listed)
        }
        assertEquals("nothing goes out before the consent", 0, fake.questions.size)
        tap("symptom-send")
        assertTrue(textOf("symptom-answer").startsWith("사진 5장을 봤어요."))
        compose.onNodeWithTag("symptom-asked").assertIsDisplayed()
        assertEquals("AI 참고 의견이며 틀릴 수 있어요.", textOf("symptom-reference"))

        val sent = fake.questions.single()
        assertEquals("false" to "true", sent.json["store"].toString() to sent.json["stream"].toString())
        assertEquals(5, sent.images.size)
        sent.images.forEach(::assertNoMetadata)
        assertEquals(2, sent.texts.size)
        assertEquals(ASKED, sent.texts.first())
        val told = sent.texts.last()
        for (expected in listOf("몬스테라", "남향 창가", "아래 잎이 노래짐", "2027-01-05", "2027-01-03")) assertTrue(expected, expected in told)
        assertFalse("비밀 흙" in told)

        tap("symptom-save")
        awaitTag("symptom-saved")
        val saved = growthRecords()
        assertEquals(2, saved.size)
        val record = saved.first { it.id != "g-old" }
        assertTrue(record.memo, record.memo.startsWith("[AI 참고, 진단 아님]") && ASKED in record.memo && "사진 5장을 봤어요." in record.memo)
        assertNoMetadata(runBlocking { AndroidGrowthPhotos(context).read(record.photo!!.id) }!!)

        val report = copiedReport()
        for (expected in listOf("Android", "fake-plant-1", "사진 5장", "합계 1555", ASKED, "과습일 수 있지만")) assertTrue(expected, expected in report)
        for (secret in fake.secrets + FakeOpenAi.EMAIL + "아래 잎이 노래짐") assertFalse(secret in report)
        assertNoSecretLeft()
    }

    @Test
    fun turningThePhoneKeepsTheQuestionThePhotosAndTheAnswer() {
        openSymptom()
        connect()
        pickPhotos(1)
        write(ASKED)
        scenario!!.recreate()
        awaitTag("symptom-photo-0")
        send()
        awaitTag("symptom-answer")
        scenario!!.recreate()
        awaitTag("symptom-answer")
        assertEquals(ASKED, fake.questions.single().texts.first())
    }

    @Test
    fun refusalsAreShownInWordsAndTheConnectionStays() {
        openSymptom()
        connect()
        pickPhotos(1)
        write(ASKED)
        fake.mode = Mode.USAGE_LIMIT
        send()
        assertTrue("한도" in textOf("symptom-problem"))
        awaitTag("chatgpt-usage")
        for ((mode, expected) in listOf(Mode.CUT_STREAM to "끊", Mode.FAILED_MID_STREAM to "")) {
            fake.mode = mode
            tap("symptom-again")
            tap("symptom-send")
            awaitTag("symptom-problem")
            assertTrue(expected in textOf("symptom-problem"))
            assertFalse("no partial answer", shown("symptom-answer") || shown("symptom-save") || "사진 1장을 봤어요." in screenText())
        }
        fake.mode = Mode.REVOKED
        tap("symptom-again")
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
        write(ASKED)
        send()
        awaitTag("symptom-answer")
        // The server ended the first access and refresh token at the refresh, and takes only the new access token.
        assertEquals("the kept session needed no other refresh", 2, fake.to("/api/accounts/oauth/token").size)
        assertEquals(1, (fake.to("/v1/models") + fake.questions).map { it.headers["authorization"] }.toSet().size)

        // The new refresh token was kept, too: the next refresh is accepted with it.
        val old = issued.last().form.getValue("refresh_token")
        fake.endAccessTokens()
        tap("symptom-edit")
        write("물을 줄일까요?")
        send()
        awaitTag("symptom-answer")
        assertEquals(listOf(ASKED, "물을 줄일까요?"), fake.questions.map { it.texts.first() }.distinct())
        val last = fake.to("/api/accounts/oauth/token").last().form
        assertEquals("refresh_token", last["grant_type"])
        assertFalse("the first refresh token is not used again", old == last["refresh_token"])
        assertNoSecretLeft()
    }

    @Test
    fun anAnswerIsShownCopiedAndSavedExactlyAsReceived() {
        openSymptom()
        connect()
        pickPhotos(1)
        write(ASKED)
        for ((index, words) in ODD_ANSWERS.withIndex()) {
            fake.words = words
            if (index > 0) {
                tap("symptom-edit")
                tap("symptom-last-answer")
                assertEquals("the last answer is still there", ODD_ANSWERS[index - 1], textOf("symptom-answer"))
                tap("symptom-edit")
            }
            send()
            assertEquals(words, textOf("symptom-answer"))
            assertTrue(copiedReport().endsWith("\n답:\n$words"))
            tap("symptom-save")
            awaitTag("symptom-saved")
            assertEquals(1, growthRecords().count { it.memo.endsWith("\n답:\n$words") })
        }
        assertEquals(ODD_ANSWERS.size, growthRecords().size)
    }

    @Test
    fun aLongAnswerIsWholeOnTheScreenAndARecordKeepsOnlyWholeLinesOfIt() {
        openSymptom()
        connect()
        pickPhotos(1)
        val asked = ASKED.padEnd(1000, '가')
        write(asked)
        val fits = "잎이 노래요. ".repeat(249) + "답".repeat(7) + "."
        assertEquals(2000, fits.length)
        val oneLine = "사진의 식물은 Acer palmatum Thunb. 종일 수 있으니 " + "잎에 난 반점을 살펴보면서 ".repeat(300) + "답해요."
        val cases = listOf(
            fits to fits,
            oneLine to "(답이 너무 길어 기록에 담지 못했어요.)",
            "빛이 충분해 보여요.\n$oneLine" to "빛이 충분해 보여요.\n(기록에 다 담지 못해 줄였어요.)",
        )

        for ((words, kept) in cases) {
            fake.words = words
            tap("symptom-review")
            tap("symptom-instructions")
            val shown = textOf("symptom-instructions-text")
            assertTrue(shown, "공백을 포함해 2000자 안에서" in shown)
            tap("symptom-send")
            assertEquals(words, textOf("symptom-answer"))
            assertEquals("what was shown is what was sent", JsonPrimitive(shown), fake.questions.last().json["instructions"])
            assertTrue(copiedReport().endsWith("\n답:\n$words"))

            tap("symptom-save")
            awaitTag("symptom-saved")
            val record = growthRecords().single { it.memo.endsWith("\n질문: $asked\n답:\n$kept") }
            assertNoMetadata(runBlocking { AndroidGrowthPhotos(context).read(record.photo!!.id) }!!)
            tap("symptom-edit")
        }
    }

    @Test
    fun neitherAnEmptyQuestionNorAnEmptyAnswerPasses() {
        openSymptom()
        connect()
        pickPhotos(1)
        compose.waitUntil(30_000) { "Fake Plant 1" in textOf("symptom-model") }
        for (empty in listOf("", " \n ")) {
            write(empty)
            awaitTag("symptom-missing")
            compose.onNodeWithTag("symptom-review").assertIsNotEnabled()
        }
        write(ASKED)
        compose.waitUntil(10_000) { !shown("symptom-missing") }
        compose.onNodeWithTag("symptom-review").assertIsEnabled()

        fake.words = " \n"
        send()
        assertEquals(Problem.EMPTY_ANSWER.title, textOf("symptom-problem"))
        assertFalse(shown("symptom-answer") || shown("symptom-save"))
        assertTrue("empty_answer" in copiedReport())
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
