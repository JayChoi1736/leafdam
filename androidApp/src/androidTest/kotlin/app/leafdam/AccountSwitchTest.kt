package app.leafdam

import android.system.Os
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.UnsentChanges
import app.leafdam.ui.ERROR_PASSWORD
import app.leafdam.ui.MESSAGE_DELETED
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.NOTE_SIGN_OUT_ANYWAY
import app.leafdam.ui.TITLE_SENT_AND_SIGNED_OUT
import app.leafdam.ui.WITHDRAW_WARNING
import app.leafdam.ui.unsentLeftMessage
import app.leafdam.ui.unsentNotice
import app.leafdam.ui.KEPT_LOCAL
import io.github.jan.supabase.auth.auth
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.json.JSONObject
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
private const val PASSWORD = "local-only-pw"
private const val WRONG_PASSWORD = "wrong-password"
private val TODAY = LocalDate.parse("2027-01-12").toEpochDays()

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
    private val savedGoogle = LeafdamEnvironment.googleSignIn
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

    private fun jwt(userId: String): String { // session_id as in every token of the real server
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated","session_id":"$userId"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /** Holds the answer to a sign-out while set. */
    @Volatile
    private var logoutGate: CompletableDeferred<Unit>? = null

    /** Every delete-account request: the Authorization header it carried. */
    private val deletions = CopyOnWriteArrayList<String?>()

    private val idTokenSignInBodies = CopyOnWriteArrayList<String>()

    /**
     * Password sign-in answers with a session of the account the email names (a wrong password is
     * refused), a Google ID token with a session of A; a refresh is refused, as for a session ended
     * elsewhere; sign-out is accepted; delete-account deletes the account.
     */
    private val fakeServer = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        val grant = request.url.parameters["grant_type"].takeIf { request.url.encodedPath.endsWith("/token") }
        when {
            request.url.encodedPath.endsWith("/logout") -> {
                logoutGate?.await()
                respond("", HttpStatusCode.NoContent)
            }
            request.url.encodedPath.endsWith("/functions/v1/delete-account") -> {
                deletions += request.headers[HttpHeaders.Authorization]
                respond("""{"status":"deleted"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            grant == "password" && "\"password\":\"$WRONG_PASSWORD\"" in body -> respond(
                """{"code":400,"error_code":"invalid_credentials","msg":"Invalid login credentials"}""",
                HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
            grant == "password" -> {
                val email = Regex("\"email\":\"([^\"]+)\"").find(body)!!.groupValues[1]
                session(mapOf(EMAIL_A to USER_A, EMAIL_B to USER_B).getValue(email), email, "email")
            }
            grant == "id_token" -> {
                idTokenSignInBodies += body
                session(USER_A, EMAIL_A, "google")
            }
            grant == "refresh_token" -> respond(
                """{"code":400,"error_code":"refresh_token_not_found","msg":"Invalid Refresh Token"}""",
                HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
            else -> error("unexpected request ${request.url}")
        }
    }

    private fun MockRequestHandleScope.session(userId: String, email: String, provider: String) = respond(
        """{"access_token":"${jwt(userId)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-$userId",""" +
            """"user":{"id":"$userId","aud":"authenticated","role":"authenticated","email":"$email","app_metadata":{"providers":["$provider"]},""" +
            """"identities":[{"id":"1","identity_id":"1","user_id":"$userId","identity_data":{},"provider":"$provider"}]}}""",
        HttpStatusCode.OK,
        headersOf(HttpHeaders.ContentType, "application/json"),
    )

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
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.serverConfig = saved.first
        LeafdamEnvironment.httpEngine = saved.second
        LeafdamEnvironment.unsentChanges = saved.third
        LeafdamEnvironment.googleSignIn = savedGoogle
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

    private fun addPlant(name: String, expectedId: Long) {
        compose.addPlant(name)
        compose.awaitTag("plant-item-$expectedId")
    }

    private fun activePartition(): Partition =
        runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

    private fun signIn(email: String) {
        compose.openAccount()
        compose.typeAccount(email, PASSWORD)
        compose.submitSignIn()
        val userId = mapOf(EMAIL_A to USER_A, EMAIL_B to USER_B).getValue(email)
        compose.waitUntil(10_000) { activePartition() == Partition.Account(userId) }
        compose.awaitSignedIn(email)
    }

    /** Signs out from 설정 with nothing waiting; no plant is shown after that. */
    private fun signOut() {
        compose.openAccount()
        compose.tap("sign-out")
        compose.awaitText("account-message", MESSAGE_SIGNED_OUT)
        assertEquals(Partition.Guest, activePartition())
        compose.tap("back")
        compose.awaitSignedOut()
        assertPlantsShown()
    }

    private fun shownPlants(): Set<Long> = (1L..3L).filter { compose.isShown("plant-item-$it") }.toSet()

    /** Waits until 내 식물 has loaded and shows exactly these plants (by id), then checks it stays so. */
    private fun assertPlantsShown(vararg plantIds: Long) {
        val expected = plantIds.toSet()
        compose.openTab(Tab.PLANTS)
        compose.waitUntil(10_000) {
            compose.isShown("add-plant") && (expected.isNotEmpty() || compose.isShown("plants-empty")) && shownPlants() == expected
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
        assertPlantsShown(1) // A takes over what was made before signing in
        addPlant("몬스테라", 2)
        compose.setWatering(2, 3, TODAY)
        compose.openTab(Tab.TODAY)
        compose.tap("done-2") // watering history for A's plant
        compose.awaitText("snackbar", "몬스테라 물주기 완료 · 다음 1월 15일")
        compose.awaitText("today-empty", "오늘 남은 돌봄이 없어요")

        signOut()
        compose.openTab(Tab.TODAY)
        compose.awaitText("today-empty", "식물과 함께\n하루를 시작해요")

        signIn(EMAIL_B)
        assertPlantsShown()
        compose.openTab(Tab.TODAY)
        compose.awaitText("today-empty", "식물과 함께\n하루를 시작해요")
        addPlant("스투키", 3)
        assertPlantsShown(3)
        signOut()

        signIn(EMAIL_A)
        assertPlantsShown(1, 2)
        compose.openPlant(2)
        compose.awaitText("detail-name", "몬스테라")
        compose.openHistory()
        compose.awaitTag("history-0")
        compose.tap("back")
        compose.tap("back")

        // A restart restores A's session and opens on A's records, never B's.
        restart()
        compose.awaitSignedIn(EMAIL_A)
        assertPlantsShown(1, 2)
        assertEverySendUsedItsOwnSession()
    }

    /** The draft on screen is the guest's; A's sign-in finishes before the new activity draws anything. */
    @Test
    fun aSwitchWhileTheActivityIsMadeAnewLeavesNoDraftOfTheLastPartition() {
        launch()
        compose.openTab(Tab.PLANTS)
        compose.tap("add-plant")
        compose.type("plant-name", "손님 식물")
        scenario!!.onActivity { activity ->
            activity.recreate()
            runBlocking(Dispatchers.IO) {
                LeafdamEnvironment.accounts(context)!!.signIn(EMAIL_A, PASSWORD)
                AccountPartitions(LeafdamEnvironment.database(context)).show(Partition.Account(USER_A))
            }
        }
        compose.awaitTag("today-date")
        assertPlantsShown()
        compose.tap("add-plant")
        assertEquals("", compose.textsOf("plant-name").first())
    }

    /** The account screen closes by itself after signing in, back to where it was opened, also once A's records are shown. */
    @Test
    fun signingInFromSettingsLeadsBackToSettings() {
        launch()
        compose.openAccount()
        compose.typeAccount(EMAIL_A, PASSWORD)
        compose.submitSignIn()
        compose.waitUntil(10_000) { activePartition() == Partition.Account(USER_A) }
        // The switch reaches the screens a moment after the database.
        val settled = System.currentTimeMillis() + 1_000
        compose.waitUntil(5_000) { System.currentTimeMillis() > settled }
        compose.onNodeWithTag("tab-settings").assertIsSelected()
        compose.awaitText("open-account", EMAIL_A)
    }

    @Test
    fun signingOutEndsTheSessionAlsoWhenTheScreenIsLeftMeanwhile() {
        launch()
        signIn(EMAIL_A)
        addPlant("몬스테라", 1)
        val gate = CompletableDeferred<Unit>()
        logoutGate = gate
        compose.openAccount()
        compose.tap("sign-out")
        compose.waitUntil(10_000) { activePartition() == Partition.Guest }
        compose.tap("back")
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("back waits for the sign-out", compose.isShown("back"))

        scenario!!.recreate()
        gate.complete(Unit)
        compose.awaitText("account-message", MESSAGE_SIGNED_OUT)
        compose.tap("back")
        compose.awaitSignedOut()
        assertPlantsShown()
        restart()
        compose.awaitSignedOut()
        assertPlantsShown()
    }

    @Test
    fun signingOutWithUnsentChangesOffersSyncFirstAndKeepsThemForTheSameAccount() {
        unsent.waiting[USER_A] = 3
        launch()
        signIn(EMAIL_A)
        addPlant("몬스테라", 1)

        // ACC-04: the count is shown before anything happens, and syncing first is the main action.
        compose.openAccount()
        compose.tap("sign-out")
        compose.awaitText("unsent-notice", unsentNotice(3))
        compose.onNodeWithTag("sign-out-anyway-note").assertTextEquals(NOTE_SIGN_OUT_ANYWAY)
        val sync = compose.onNodeWithTag("sync-then-sign-out").fetchSemanticsNode().boundsInRoot.top
        val anyway = compose.onNodeWithTag("sign-out-anyway").fetchSemanticsNode().boundsInRoot.top
        assertTrue("기록을 보내고 로그아웃 comes first", sync < anyway)

        // (a) Offline: nothing could be sent, so A stays signed in with its records.
        compose.tap("sync-then-sign-out")
        compose.awaitText("account-message", unsentLeftMessage(3))
        compose.onNodeWithTag("account-email").assertTextEquals(EMAIL_A)
        assertEquals(USER_A to USER_A, unsent.sends.last())
        compose.tap("sign-out-cancel")
        compose.awaitTag("sign-out")

        // (b) Signing out anyway keeps A's 3 changes on this device, out of sight.
        compose.tap("sign-out")
        compose.tap("sign-out-anyway")
        compose.awaitText("account-message", MESSAGE_SIGNED_OUT)
        compose.tap("back")
        compose.awaitSignedOut()
        assertPlantsShown()
        assertEquals(3, unsent.waiting[USER_A])

        // B signs in and out: nothing of A is shown or sent with B's session; B had nothing waiting, so no question.
        unsent.online = true
        signIn(EMAIL_B)
        assertPlantsShown()
        signOut()
        assertEquals(3, unsent.waiting[USER_A])
        assertTrue(unsent.sends.none { it.first == USER_A && it.second != USER_A })

        // A signs in again: A's records are back and A's changes go out with A's session (ACC-06).
        signIn(EMAIL_A)
        assertPlantsShown(1)
        compose.waitUntil(10_000) { unsent.waiting[USER_A] == 0 }
        assertEverySendUsedItsOwnSession()

        // With a connection "기록을 보내고 로그아웃" sends and then signs out.
        unsent.waiting[USER_A] = 2
        compose.openAccount()
        compose.tap("sign-out")
        compose.awaitText("unsent-notice", unsentNotice(2))
        compose.tap("sync-then-sign-out")
        compose.awaitText("account-message", MESSAGE_SIGNED_OUT)
        compose.node("account-answer").assertTextEquals(TITLE_SENT_AND_SIGNED_OUT)
        assertEquals(0, unsent.waiting[USER_A])
        compose.awaitGone("sign-out")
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

        compose.openAccount()
        compose.tap("withdraw-open")
        compose.awaitText("withdraw-warning", WITHDRAW_WARNING)
        compose.tap("withdraw-dismiss")
        compose.awaitGone("withdraw-warning")
        assertEquals("nothing goes without a yes", emptyList<String?>(), deletions.toList())
        compose.openWithdrawal()
        compose.type("account-password", WRONG_PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("account-password-error", "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT_LOCAL")
        assertEquals("nothing was asked to be deleted", emptyList<String?>(), deletions.toList())
        compose.onNodeWithTag("withdraw-reauth-email").assertTextEquals(EMAIL_A)
        compose.tap("withdraw-cancel")
        compose.awaitGone("withdraw-confirm")
        compose.awaitTag("sign-out")
        assertEquals(1, localRowsOf(context, USER_A).first)

        compose.openWithdrawal()
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("account-deleted", MESSAGE_DELETED)
        compose.awaitText("account-deleted-email", EMAIL_A)
        assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
        compose.waitUntil(10_000) { localRowsOf(context, USER_A) == (0 to 0) }
        assertEquals(Partition.Guest, activePartition())
        assertEquals("B's plant stays", 1, localRowsOf(context, USER_B).first)

        // Until it is acknowledged the notice stays, also on 오늘 after a restart.
        restart()
        compose.awaitText("account-deleted-notice", MESSAGE_DELETED)
        compose.awaitText("account-deleted-notice-email", EMAIL_A)
        assertPlantsShown()
        compose.openTab(Tab.TODAY)
        compose.tap("deleted-ack")
        compose.awaitGone("account-deleted-notice")
        compose.awaitSignedOut()
        compose.onNodeWithTag("account-deleted-notice").assertDoesNotExist()
        restart()
        compose.awaitSignedOut()
        assertPlantsShown()

        signIn(EMAIL_B)
        assertPlantsShown(1)
        assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
    }

    /** Google is how people join (docs/auth-client.md); such an account has no password, so Google also signs it in again and confirms a withdrawal. */
    @Test
    fun aGoogleAccountJoinsSignsInAgainAndWithdrawsWithGoogle() {
        val clientId = "1234-test.apps.googleusercontent.com"
        val token = fakeGoogleIdToken(clientId, "nonce")
        LeafdamEnvironment.serverConfig = LeafdamEnvironment.serverConfig.copy(googleWebClientId = clientId)
        LeafdamEnvironment.googleSignIn = { activity, id ->
            GoogleCredentials(activity, id, getCredential = { _, _ -> googleAnswer(token) }, newNonce = { "raw-nonce-1" })
        }
        launch()
        compose.openAccount()
        compose.tap("google-sign-in")
        compose.waitUntil(10_000) { activePartition() == Partition.Account(USER_A) }
        compose.awaitSignedIn(EMAIL_A)
        val sent = JSONObject(idTokenSignInBodies.single())
        assertEquals("google", sent.getString("provider"))
        assertEquals(token, sent.getString("id_token"))
        assertEquals("raw-nonce-1", sent.getString("nonce"))

        compose.openAccount()
        compose.awaitTag("sign-out")
        runBlocking { LeafdamEnvironment.accounts(context)!!.sessionRefused() }
        compose.awaitTag("reauth-message")
        compose.awaitTag("google-sign-in")
        assertFalse("an account that never had a password is not asked for one", compose.isShown("account-password"))
        compose.tap("google-sign-in")
        compose.awaitSignedIn(EMAIL_A)
        assertEquals(2, idTokenSignInBodies.size)

        compose.openAccount()
        compose.openWithdrawal()
        compose.awaitTag("withdraw-google")
        assertFalse(compose.isShown("account-password"))
        compose.tap("withdraw-google")
        compose.awaitText("account-deleted", MESSAGE_DELETED)
        assertEquals(3, idTokenSignInBodies.size)
        assertEquals(listOf<String?>("Bearer ${jwt(USER_A)}"), deletions.toList())
        compose.tap("deleted-ack")
        compose.awaitSignedOut()
        assertEquals(0 to 0, localRowsOf(context, USER_A))
    }

    /** On a narrow phone with large text, too: the warning is long, and the button that acts must not slip under the keyboard. */
    @Test
    fun withdrawingKeepsThePasswordAndItsButtonAboveTheKeyboard() = onSmallScreen {
        launch()
        signIn(EMAIL_A)
        compose.openAccount()
        compose.openWithdrawal()
        compose.node("account-password").performClick()
        compose.awaitAboveKeyboard(scenario!!, "account-password", "withdraw-cancel", "withdraw-confirm")
        compose.onNodeWithTag("account-password").performTextInput("1234")
        compose.tap("withdraw-confirm")
        compose.awaitAboveKeyboard(scenario!!, "account-password", "account-password-error", "withdraw-confirm")
        compose.onNodeWithTag("account-password").performTextInput("5") // still too short
        compose.onNodeWithTag("account-password-error").assertTextEquals(ERROR_PASSWORD)
        compose.onNodeWithTag("account-password").performTextInput("6")
        compose.onNodeWithTag("account-password-error").assertDoesNotExist()

        compose.type("account-password", WRONG_PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("account-password-error", "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT_LOCAL")
        compose.awaitWhole("account-password-error")
        assertEquals(emptyList<String?>(), deletions.toList())

        compose.node("account-password").performClick() // the keyboard comes back only when asked for
        compose.onNodeWithTag("account-password").assertIsFocused().performTextInput("1")
        compose.awaitAboveKeyboard(scenario!!, "account-password", "withdraw-confirm")
        scenario!!.close()
    }

    /**
     * ACC-08: storage refuses to delete a photo file of the deleted account (the app's photo folder
     * is read-only for a while). "확인" then keeps the notice and says the files are not all gone,
     * on the account screen and on 오늘 after a restart, while the account's records stay out of
     * sight. Once storage lets go, the next start deletes the file and then the records, and "확인"
     * signs the device out.
     */
    @Test
    fun aPhotoFileStorageRefusesToDeleteKeepsTheNoticeUntilTheFileIsGone() {
        val kept = File(context.filesDir, "growth-photos")
        if (kept.exists()) Os.chmod(kept.path, WRITABLE_DIR)
        kept.deleteRecursively()
        launch()
        signIn(EMAIL_A)
        addPlant("몬스테라", 1)
        val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
        runBlocking {
            val photo = GrowthPhoto("p-a", "content://media/external/images/media/1", "image/png", 3, now)
            assertTrue(GrowthRepository(LeafdamEnvironment.database(context)).save("g-a", 1, TODAY, "사진", photo, now) is GrowthSaveResult.Saved)
            assertTrue(AndroidGrowthPhotos(context).store("p-a", byteArrayOf(1, 2, 3)))
        }
        try {
            Os.chmod(kept.path, READ_ONLY_DIR)
            assertFalse("storage refuses to delete files in the folder", File(kept, "p-a").delete())
            compose.openAccount()
            compose.openWithdrawal()
            compose.type("account-password", PASSWORD)
            compose.tap("withdraw-confirm")
            compose.awaitText("account-deleted", MESSAGE_DELETED)
            compose.tap("deleted-ack")
            compose.awaitText("deleted-files-left", MESSAGE_DELETED_FILES_LEFT)
            compose.onNodeWithTag("account-deleted-title").assertExists()
            assertTrue("the refused file is still there", File(kept, "p-a").isFile)
            assertEquals("A's plant stays, out of sight", 1, localRowsOf(context, USER_A).first)
            assertEquals(1, countRows(context, "SELECT COUNT(*) FROM growth_photos"))
            assertEquals(Partition.Guest, activePartition())

            restart()
            compose.awaitText("account-deleted-notice", MESSAGE_DELETED)
            assertPlantsShown()
            compose.openTab(Tab.TODAY)
            compose.tap("deleted-ack")
            compose.awaitText("deleted-files-left", MESSAGE_DELETED_FILES_LEFT)
            assertTrue(File(kept, "p-a").isFile)
            assertEquals(1, localRowsOf(context, USER_A).first)

            // Storage lets go: the next start deletes the file and A's records; the notice waits for "확인".
            Os.chmod(kept.path, WRITABLE_DIR)
            restart()
            compose.waitUntil(10_000) { !File(kept, "p-a").exists() && localRowsOf(context, USER_A) == (0 to 0) }
            assertEquals(0, countRows(context, "SELECT COUNT(*) FROM growth_photos"))
            compose.awaitText("account-deleted-notice", MESSAGE_DELETED)
            compose.tap("deleted-ack")
            compose.awaitGone("account-deleted-notice")
            compose.awaitSignedOut()
            compose.onNodeWithTag("account-deleted-notice").assertDoesNotExist()
            assertPlantsShown()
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
