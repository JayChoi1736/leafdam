package app.leafdam

import android.system.Os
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
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.chatgpt.CHATGPT_STORE_DIR
import app.leafdam.chatgpt.Endpoints
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.UnsentChanges
import app.leafdam.fake.FakeOpenAi
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.NOTE_SIGN_OUT_ANYWAY
import app.leafdam.ui.WITHDRAW_WARNING
import app.leafdam.ui.deletedMessage
import app.leafdam.ui.unsentLeftMessage
import app.leafdam.ui.unsentNotice
import app.leafdam.ui.withdrawProblemMessage
import io.github.jan.supabase.auth.auth
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.After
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
private const val WRONG_PASSWORD = "wrong-password"

/**
 * Two accounts on one device through the real activity and Room file (docs/account-partition.md):
 * account A keeps "몬스테라", account B "스투키" (account-data-boundary ACC-04, ACC-05, ACC-06). The
 * account server is a fake that signs in a@ as A and b@ as B; [FakeUnsent] stands in for the change
 * queue and records which account's changes were sent under which session.
 */
class AccountSwitchTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val saved = Triple(LeafdamEnvironment.serverConfig, LeafdamEnvironment.httpEngine, LeafdamEnvironment.unsentChanges)
    private val unsent = FakeUnsent()

    /** Waiting changes per account. [send] sends them only while that account's session is the client's. */
    private inner class FakeUnsent : UnsentChanges {
        val waiting = ConcurrentHashMap<String, Int>()

        @Volatile
        var online = false

        /** (account asked for, account of the client's session at that moment) for every send. */
        val sends = CopyOnWriteArrayList<Pair<String, String?>>()

        override suspend fun count(userId: String) = waiting[userId] ?: 0

        override suspend fun send(userId: String): Int {
            val session = LeafdamEnvironment.accounts(context)?.supabase?.auth?.currentSessionOrNull()?.user?.id
            sends += userId to session
            if (online && session == userId) waiting[userId] = 0
            return waiting[userId] ?: 0
        }
    }

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /** Every delete-account request: the Authorization header it carried. */
    private val deletions = CopyOnWriteArrayList<String?>()

    /**
     * Password sign-in answers with a session of the account the email names (a wrong password is
     * refused); sign-out is accepted; delete-account deletes the account.
     */
    private val fakeServer = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        when {
            request.url.encodedPath.endsWith("/logout") -> respond("", HttpStatusCode.NoContent)
            request.url.encodedPath.endsWith("/functions/v1/delete-account") -> {
                deletions += request.headers[HttpHeaders.Authorization]
                respond("""{"status":"deleted"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            request.url.encodedPath.endsWith("/token") && request.url.parameters["grant_type"] == "password" &&
                "\"password\":\"$WRONG_PASSWORD\"" in body -> respond(
                """{"code":400,"error_code":"invalid_credentials","msg":"Invalid login credentials"}""",
                HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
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
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.unsentChanges = unsent
        // 2027-01-12 08:00 in Seoul, so a schedule due "today" is fixed.
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        kotlinx.coroutines.runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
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
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Closes the activity, the database and the account client, then opens them again from storage. */
    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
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

    private fun awaitTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitNoTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }
    }

    private fun awaitText(tag: String, expected: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") == expected
            }
        }
    }

    private fun addPlant(name: String, expectedId: Long) {
        tap("add-plant")
        type("plant-name", name)
        tap("save")
        awaitTag("plant-item-$expectedId")
    }

    private fun activePartition(): Partition =
        kotlinx.coroutines.runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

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

    /** From home: signs out with nothing waiting and goes back to home. */
    private fun signOut() {
        tap("open-account")
        tap("sign-out")
        awaitText("account-message", MESSAGE_SIGNED_OUT)
        assertEquals(Partition.Guest, activePartition())
        tap("back")
        assertHomeShows()
    }

    private fun shownPlants(): Set<Long> =
        (1L..3L).filter { compose.onAllNodesWithTag("plant-item-$it").fetchSemanticsNodes().isNotEmpty() }.toSet()

    /** Waits until home has loaded and shows exactly these plants (by id), then checks it stays so. */
    private fun assertHomeShows(vararg plantIds: Long) {
        val expected = plantIds.toSet()
        compose.waitUntil(10_000) {
            val loaded = compose.onAllNodesWithTag("add-plant").fetchSemanticsNodes().isNotEmpty() &&
                (expected.isNotEmpty() || compose.onAllNodesWithTag("plants-empty").fetchSemanticsNodes().isNotEmpty())
            loaded && shownPlants() == expected
        }
        compose.waitForIdle()
        assertEquals(expected, shownPlants())
    }

    /** No send ever went out for one account under another account's session (I-2). */
    private fun assertEverySendUsedItsOwnSession() {
        unsent.sends.forEach { (asked, session) -> assertEquals("send for $asked ran under $session", asked, session) }
    }

    @Test
    fun switchingAccountsShowsOnlyTheSignedInAccountsPlantsTodayAndHistory() {
        launch()
        addPlant("고무나무", 1) // before any sign-in

        signIn(EMAIL_A)
        assertHomeShows(1) // A takes over what was made before signing in
        addPlant("몬스테라", 2)
        tap("plant-item-2")
        tap("edit-schedule")
        type("schedule-interval", "3")
        type("schedule-next-in", "0")
        tap("save")
        tap("back")
        tap("done-2") // watering history for A's plant
        awaitTag("action-message")
        awaitTag("today-empty")

        signOut()
        assertHomeShows()
        compose.onNodeWithTag("today-empty").assertExists()
        compose.onNodeWithTag("open-account").assertTextEquals("로그인 · 가입")

        signIn(EMAIL_B)
        assertHomeShows()
        compose.onNodeWithTag("today-empty").assertExists()
        addPlant("스투키", 3)
        assertHomeShows(3)
        signOut()

        signIn(EMAIL_A)
        assertHomeShows(1, 2)
        tap("plant-item-2")
        awaitText("detail-name", "몬스테라")
        awaitTag("history-0")
        tap("back")

        // A restart restores A's session and opens on A's records, never B's.
        restart()
        awaitText("account-summary", "로그인: $EMAIL_A")
        assertHomeShows(1, 2)
        assertEverySendUsedItsOwnSession()
    }

    @Test
    fun signingOutWithUnsentChangesOffersSyncFirstAndKeepsThemForTheSameAccount() {
        unsent.waiting[USER_A] = 3
        launch()
        signIn(EMAIL_A)
        addPlant("몬스테라", 1)

        // ACC-04: the count is shown before anything happens, and syncing first is the main action.
        tap("open-account")
        tap("sign-out")
        awaitText("unsent-notice", unsentNotice(3))
        compose.onNodeWithTag("sign-out-anyway-note").assertTextEquals(NOTE_SIGN_OUT_ANYWAY)
        val sync = compose.onNodeWithTag("sync-then-sign-out").fetchSemanticsNode().boundsInRoot.top
        val anyway = compose.onNodeWithTag("sign-out-anyway").fetchSemanticsNode().boundsInRoot.top
        assertTrue("동기화 후 로그아웃 comes first", sync < anyway)

        // (a) Offline: nothing could be sent, so A stays signed in with its records.
        tap("sync-then-sign-out")
        awaitText("account-message", unsentLeftMessage(3))
        compose.onNodeWithTag("account-email").assertTextEquals(EMAIL_A)
        assertEquals(USER_A to USER_A, unsent.sends.last())
        tap("sign-out-cancel")
        awaitTag("sign-out")

        // (b) Signing out anyway keeps A's 3 changes on this device, out of sight.
        tap("sign-out")
        tap("sign-out-anyway")
        awaitText("account-message", MESSAGE_SIGNED_OUT)
        tap("back")
        assertHomeShows()
        assertEquals(3, unsent.waiting[USER_A])

        // B signs in and out: nothing of A is shown or sent with B's session; B had nothing waiting, so no question.
        unsent.online = true
        signIn(EMAIL_B)
        assertHomeShows()
        signOut()
        assertEquals(3, unsent.waiting[USER_A])
        assertTrue(unsent.sends.none { it.first == USER_A && it.second != USER_A })

        // A signs in again: A's records are back and A's changes go out with A's session (ACC-06).
        signIn(EMAIL_A)
        assertHomeShows(1)
        compose.waitUntil(10_000) { unsent.waiting[USER_A] == 0 }
        assertEverySendUsedItsOwnSession()

        // With a connection "동기화 후 로그아웃" sends and then signs out.
        unsent.waiting[USER_A] = 2
        tap("open-account")
        tap("sign-out")
        awaitText("unsent-notice", unsentNotice(2))
        tap("sync-then-sign-out")
        awaitText("account-message", MESSAGE_SIGNED_OUT)
        assertEquals(0, unsent.waiting[USER_A])
        awaitNoTag("sign-out")
        assertEverySendUsedItsOwnSession()
    }

    /**
     * "계정 탈퇴" (docs/withdrawal.md): what goes and that it cannot be undone are shown first; a
     * wrong password deletes nothing; the right one signs A in again and the server deletes A with
     * that session. A's records and unsent changes leave this device at once, B's stay; the notice
     * survives a restart until it is acknowledged, then the device is signed out.
     */
    @Test
    fun withdrawingSignsInAgainThenRemovesOnlyThatAccountFromTheDevice() {
        launch()
        signIn(EMAIL_B)
        addPlant("스투키", 1)
        signOut()
        signIn(EMAIL_A)
        addPlant("몬스테라", 2)
        assertEquals(1, localRowsOf(context, USER_A).first)
        assertTrue("A has changes waiting", localRowsOf(context, USER_A).second > 0)

        tap("open-account")
        tap("withdraw-open")
        awaitText("withdraw-warning", WITHDRAW_WARNING)
        type("withdraw-password", WRONG_PASSWORD)
        tap("withdraw-confirm")
        awaitText("account-message", withdrawProblemMessage(AuthProblem.WrongCredentials, EMAIL_A))
        assertEquals("nothing was asked to be deleted", emptyList<String?>(), deletions.toList())
        compose.onNodeWithTag("account-email").assertTextEquals(EMAIL_A)
        tap("withdraw-cancel")
        awaitNoTag("withdraw-confirm")
        awaitTag("sign-out")
        assertEquals(1, localRowsOf(context, USER_A).first)

        tap("withdraw-open")
        type("withdraw-password", "local-only-pw")
        tap("withdraw-confirm")
        awaitText("account-deleted", deletedMessage(ReauthAccount(USER_A, EMAIL_A)))
        assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
        compose.waitUntil(10_000) { localRowsOf(context, USER_A) == (0 to 0) }
        assertEquals(Partition.Guest, activePartition())
        assertEquals("B's plant stays", 1, localRowsOf(context, USER_B).first)

        // Until it is acknowledged the notice stays, also on home after a restart.
        restart()
        awaitText("account-deleted-notice", deletedMessage(ReauthAccount(USER_A, EMAIL_A)))
        assertHomeShows()
        tap("deleted-ack")
        awaitText("open-account", "로그인 · 가입")
        awaitNoTag("account-deleted-notice")
        restart()
        awaitText("open-account", "로그인 · 가입")
        assertHomeShows()

        signIn(EMAIL_B)
        assertHomeShows(1)
        assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
    }

    /** docs/chatgpt-symptom.md: the ChatGPT connection belongs to one account and goes with it. */
    @Test
    fun withdrawingDeletesTheChatGptConnectionOfThatAccountOnly() {
        val fake = FakeOpenAi()
        val browser = FakeBrowser(fake.url)
        val servers = LeafdamEnvironment.openAi
        val store = File(context.filesDir, CHATGPT_STORE_DIR)
        LeafdamEnvironment.closeChatGpts()
        LeafdamEnvironment.openAi = Endpoints.fake(fake.url)
        InstrumentationRegistry.getInstrumentation().addMonitor(browser)
        fun sessions() = store.walkTopDown().count { it.isFile && "session" in it.name }
        try {
            launch()
            signIn(EMAIL_A)
            tap("open-account")
            tap("open-chatgpt")
            tap("chatgpt-sign-in")
            awaitTag("chatgpt-account")
            tap("back")
            tap("back")
            signOut()
            assertEquals("signing out keeps A's connection for A", 1, sessions())

            signIn(EMAIL_B)
            tap("open-account")
            tap("open-chatgpt")
            awaitTag("chatgpt-sign-in") // B is not connected
            tap("chatgpt-sign-in")
            awaitTag("chatgpt-account")
            assertEquals(2, sessions())
            tap("back")
            tap("withdraw-open")
            type("withdraw-password", "local-only-pw")
            tap("withdraw-confirm")
            awaitText("account-deleted", deletedMessage(ReauthAccount(USER_B, EMAIL_B)))
            compose.waitUntil(20_000) { sessions() == 1 }
        } finally {
            InstrumentationRegistry.getInstrumentation().removeMonitor(browser)
            scenario?.close()
            LeafdamEnvironment.closeChatGpts()
            LeafdamEnvironment.openAi = servers
            store.deleteRecursively()
            fake.close()
        }
    }

    /**
     * ACC-08: storage refuses to delete a photo file of the deleted account (the app's photo folder
     * is read-only for a while). "확인" then keeps the notice and says the files are not all gone,
     * on the account screen and on home after a restart, while the account's records stay out of
     * sight. Once storage lets go, the next start deletes the file and then the records, and "확인"
     * signs the device out.
     */
    @Test
    fun aPhotoFileStorageRefusesToDeleteKeepsTheNoticeUntilTheFileIsGone() {
        val kept = File(context.filesDir, "growth-photos")
        if (kept.exists()) Os.chmod(kept.path, WRITABLE_DIR)
        kept.deleteRecursively()
        val notice = deletedMessage(ReauthAccount(USER_A, EMAIL_A))
        launch()
        signIn(EMAIL_A)
        addPlant("몬스테라", 1)
        val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
        kotlinx.coroutines.runBlocking {
            val photo = GrowthPhoto("p-a", "content://media/external/images/media/1", "image/png", 3, now)
            val day = LocalDate.parse("2027-01-12").toEpochDays()
            assertTrue(GrowthRepository(LeafdamEnvironment.database(context)).save("g-a", 1, day, "사진", photo, now) is GrowthSaveResult.Saved)
            assertTrue(AndroidGrowthPhotos(context).store("p-a", byteArrayOf(1, 2, 3)))
        }
        try {
            Os.chmod(kept.path, READ_ONLY_DIR)
            assertFalse("storage refuses to delete files in the folder", File(kept, "p-a").delete())
            tap("open-account")
            tap("withdraw-open")
            type("withdraw-password", "local-only-pw")
            tap("withdraw-confirm")
            awaitText("account-deleted", notice)
            tap("deleted-ack")
            awaitText("deleted-files-left", MESSAGE_DELETED_FILES_LEFT)
            compose.onNodeWithTag("account-deleted").assertExists()
            assertTrue("the refused file is still there", File(kept, "p-a").isFile)
            assertEquals("A's plant stays, out of sight", 1, localRowsOf(context, USER_A).first)
            assertEquals(1, countRows(context, "SELECT COUNT(*) FROM growth_photos"))
            assertEquals(Partition.Guest, activePartition())

            restart()
            awaitText("account-deleted-notice", notice)
            assertHomeShows()
            tap("deleted-ack")
            awaitText("deleted-files-left", MESSAGE_DELETED_FILES_LEFT)
            assertTrue(File(kept, "p-a").isFile)
            assertEquals(1, localRowsOf(context, USER_A).first)

            // Storage lets go: the next start deletes the file and A's records; the notice waits for "확인".
            Os.chmod(kept.path, WRITABLE_DIR)
            restart()
            compose.waitUntil(10_000) { !File(kept, "p-a").exists() && localRowsOf(context, USER_A) == (0 to 0) }
            assertEquals(0, countRows(context, "SELECT COUNT(*) FROM growth_photos"))
            awaitText("account-deleted-notice", notice)
            tap("deleted-ack")
            awaitText("open-account", "로그인 · 가입")
            awaitNoTag("account-deleted-notice")
            assertHomeShows()
            assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
        } finally {
            if (kept.exists()) Os.chmod(kept.path, WRITABLE_DIR)
            kept.deleteRecursively()
        }
    }
}

/** rwx------: the app's own folder. */
private const val WRITABLE_DIR = 0b111_000_000

/** r-x------: files in it can be read but not deleted. */
private const val READ_ONLY_DIR = 0b101_000_000
