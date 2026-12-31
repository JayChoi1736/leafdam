package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdResult
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.auth.SignInMethods
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.ui.ERROR_PASSWORD
import app.leafdam.ui.MESSAGE_DELETED
import app.leafdam.ui.WITHDRAW_WARNING
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER = "11111111-1111-1111-1111-111111111111"
private const val OTHER_USER = "22222222-2222-2222-2222-222222222222"
private const val SESSION = "5e550000-0000-4000-8000-000000000001"
private const val EMAIL = "leaf@example.com"
private const val PASSWORD = "local-only-pw"
private const val WRONG_PASSWORD = "wrong-password"
private const val CLIENT_ID = "1234-test.apps.googleusercontent.com"
private const val MAIL_PAGE = "https://leafdam.example/withdraw"
private const val KEPT = "이 기기의 기록은 그대로예요."

private val GOOGLE = listOf("google")
private val BY_EMAIL = listOf("email")
private val BOTH = listOf("email", "google")

/**
 * The two pages that ask an account who it is, for every way an account can sign in, with and
 * without Google in the build (docs/auth-client.md, docs/withdrawal.md): what they offer, what they
 * say, and that a withdrawal is sent once at most. Google and the server are stand-ins; no real
 * Google account takes part.
 */
class AccountProofTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val saved = Triple(LeafdamEnvironment.serverConfig, LeafdamEnvironment.httpEngine, LeafdamEnvironment.googleSignIn)
    private var scenario: ActivityScenario<MainActivity>? = null

    /** What the server lists for the account; null: nothing, as in an answer that is not complete. */
    @Volatile
    private var providers: List<String>? = null

    @Volatile
    private var email: String? = EMAIL

    @Volatile
    private var offline = false

    /** Holds the answer to a sign-in and to the deletion while set. */
    @Volatile
    private var signInGate: CompletableDeferred<Unit>? = null

    @Volatile
    private var deletionGate: CompletableDeferred<Unit>? = null

    /** The answer to the deletion; null: it gets lost. */
    @Volatile
    private var deletion: Pair<HttpStatusCode, String>? = HttpStatusCode.OK to """{"status":"deleted"}"""

    @Volatile
    private var withdrawn = "false"

    /** What the app sent, without the sign-in that prepares a test. */
    private val sent = CopyOnWriteArrayList<String>()

    private val google = object : GoogleIdTokens {
        @Volatile
        var result: GoogleIdResult = GoogleIdResult.Token("google-id-token", "raw-nonce")

        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun request(): GoogleIdResult {
            gate?.await()
            return result
        }

        override suspend fun clear() = Unit
    }

    private val server = MockEngine { request ->
        val path = request.url.encodedPath
        val grant = request.url.parameters["grant_type"]
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        if (offline) throw IOException("offline")
        when {
            grant == "refresh_token" -> json("""{"code":400,"error_code":"refresh_token_not_found","msg":"gone"}""", HttpStatusCode.BadRequest)
            grant != null -> {
                sent += grant
                signInGate?.await()
                when {
                    WRONG_PASSWORD in body -> json("""{"code":400,"error_code":"invalid_credentials","msg":"wrong"}""", HttpStatusCode.BadRequest)
                    "other-google-account" in body -> json(session(OTHER_USER))
                    else -> json(session(USER))
                }
            }
            path.endsWith("/logout") -> {
                sent += "logout"
                respond("", HttpStatusCode.NoContent)
            }
            path.endsWith("/delete-account") -> {
                sent += "delete"
                deletionGate?.await()
                deletion?.let { (status, answer) -> json(answer, status) } ?: throw IOException("answer lost")
            }
            path.endsWith("/session_withdrawn") -> {
                sent += "check"
                assertEquals("""{"session_id":"$SESSION"}""", body)
                json(withdrawn)
            }
            else -> json("{}", HttpStatusCode.ServiceUnavailable) // the change queue; nothing here is about it
        }
    }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun session(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun part(json: String) = encoder.encodeToString(json.toByteArray())
        val token = part("""{"alg":"HS256","typ":"JWT"}""") + "." + part("""{"sub":"$userId","role":"authenticated","session_id":"$SESSION"}""") + ".c2ln"
        val identities = providers?.joinToString(",") { """{"id":"$it","identity_id":"$it","user_id":"$userId","identity_data":{},"provider":"$it"}""" }
        val listed = providers?.joinToString(",") { "\"$it\"" }
        val methods = if (providers == null) "" else ""","app_metadata":{"providers":[$listed]},"identities":[$identities]"""
        val address = email?.let { ""","email":"$it"""" }.orEmpty()
        return """{"access_token":"$token","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-$userId",""" +
            """"user":{"id":"$userId","aud":"authenticated","role":"authenticated"$address$methods}}"""
    }

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.httpEngine = server
        LeafdamEnvironment.googleSignIn = { _, _ -> google }
    }

    @After
    fun cleanUp() {
        listOf(signInGate, deletionGate, google.gate).forEach { it?.complete(Unit) }
        wipe()
        LeafdamEnvironment.serverConfig = saved.first
        LeafdamEnvironment.httpEngine = saved.second
        LeafdamEnvironment.googleSignIn = saved.third
    }

    private fun wipe() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private val accounts: Accounts get() = LeafdamEnvironment.accounts(context)!!

    /** The app on 설정 with the account signed in, in a build with ([googleHere]) or without Google. */
    private fun signedIn(providers: List<String>?, googleHere: Boolean = true, email: String? = EMAIL, mailPage: String = "") {
        wipe()
        this.providers = providers
        this.email = email
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key", if (googleHere) CLIENT_ID else "", withdrawalPageUrl = mailPage)
        scenario = ActivityScenario.launch(MainActivity::class.java) // the client reads its session only while the app is in front
        runBlocking {
            withTimeout(10_000) { accounts.awaitReady() }
            accounts.signIn("typed@example.com", PASSWORD)
        }
        compose.awaitSignedIn(email ?: "이메일 없는 계정")
        sent.clear()
    }

    private suspend fun awaitAccount(wanted: (AccountState) -> Boolean) = withTimeout(10_000) {
        while (!wanted(accounts.state.value)) kotlinx.coroutines.delay(20)
    }

    /** Ends the session as the server does and opens the page that asks to sign in again. */
    private fun openReauth() {
        runBlocking {
            accounts.sessionRefused()
            awaitAccount { it is AccountState.ReauthRequired }
        }
        sent.clear()
        compose.openAccount()
        compose.awaitTag("reauth-message")
    }

    private fun openWithdraw() {
        compose.openAccount()
        compose.openWithdrawal()
    }

    /** Closes the app and opens it again from what is stored. */
    private fun restart(change: suspend (KeystoreSecretStore) -> Unit = {}) {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        runBlocking { change(KeystoreSecretStore(context)) }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** The stored session as the version before this one left it: without the methods. */
    private suspend fun KeystoreSecretStore.asStoredBefore(expired: Boolean = false) {
        val session = JSONObject(read("session")!!)
        assertTrue("this version stores the methods", session.has("leafdam_sign_in_methods"))
        session.remove("leafdam_sign_in_methods")
        if (expired) session.put("expiresAt", "2026-12-01T00:00:00Z")
        write("session", session.toString())
    }

    private fun keyboardOpen(): Boolean {
        var open = false
        scenario!!.onActivity { open = ViewCompat.getRootWindowInsets(it.window.decorView)!!.isVisible(WindowInsetsCompat.Type.ime()) }
        return open
    }

    private fun awaitKeyboard(open: Boolean) = compose.waitUntil("the keyboard ${if (open) "open" else "closed"}", 10_000) { keyboardOpen() == open }

    /** Every button of the page there is, so that nothing is offered that cannot work. */
    private fun assertOffers(vararg tags: String) {
        val all = listOf(
            "account-password", "change-way", "google-sign-in", "sign-in", "forget-account",
            "withdraw-google", "withdraw-confirm", "withdraw-cancel", "account-email-input",
        )
        compose.waitForIdle()
        assertEquals(tags.toSet(), all.filter { compose.isShown(it) }.toSet())
        assertFalse("the page opens without the keyboard", keyboardOpen())
    }

    private class Case(
        val name: String,
        val providers: List<String>?,
        val googleHere: Boolean,
        val email: String?,
        val reauth: String,
        val withdraw: String,
        val offers: Set<String>,
        val help: String? = null,
    )

    private val cases = run {
        val pickGoogle = "기존에 쓰던 Google 계정을 골라 주세요. $KEPT" to "인터넷에 연결한 뒤 지금 로그인한 Google 계정을 골라 주세요."
        val typePassword = "이 계정의 비밀번호를 다시 입력해 주세요. $KEPT" to "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요."
        val ifGoogle = "Google로 로그인해 왔다면 기존에 쓰던 Google 계정을 골라 주세요. $KEPT" to "Google로 로그인했다면 지금 로그인한 Google 계정을 골라 주세요."
        val ifPassword = "이메일로 로그인해 왔다면 이 계정의 비밀번호를 입력해 주세요."
        val noWay = "이 버전에서는 이 계정으로 다시 로그인할 수 없어요." to "이 버전에서는 본인 확인을 할 수 없어요."
        val other = "Google 로그인을 지원하는 잎담에서 다시 시도해 주세요."
        val none = "지금은 이 계정을 확인할 방법이 없어요."
        listOf(
            Case("1 Google", GOOGLE, true, EMAIL, pickGoogle.first, pickGoogle.second, setOf("google")),
            Case("1 Google, no address", GOOGLE, true, null, pickGoogle.first, pickGoogle.second, setOf("google")),
            Case("2 password", BY_EMAIL, true, EMAIL, typePassword.first, typePassword.second, setOf("password")),
            Case("3 both", BOTH, true, EMAIL, pickGoogle.first, pickGoogle.second, setOf("google", "change")),
            Case("4 unknown", null, true, EMAIL, ifGoogle.first, ifGoogle.second, setOf("google", "change")),
            Case("5 Google, build without it", GOOGLE, false, EMAIL, noWay.first, noWay.second, emptySet(), other),
            Case("6 unknown, build without Google", null, false, EMAIL, "$ifPassword $KEPT", ifPassword, setOf("password")),
            Case("7 both, build without Google", BOTH, false, EMAIL, typePassword.first, typePassword.second, setOf("password")),
            Case("8 unknown, no address", null, true, null, ifGoogle.first, ifGoogle.second, setOf("google")),
            Case("9 unknown, no address, build without Google", null, false, null, noWay.first, noWay.second, emptySet(), none),
        )
    }

    private fun check(case: Case, tag: String, steps: String, google: String, password: String, always: String) {
        compose.awaitText(tag, steps)
        assertEquals(case.name, listOf(steps), compose.textsOf(tag))
        assertEquals(case.name, listOf(case.email ?: "이메일 없는 계정"), compose.textsOf("$tag-email"))
        assertEquals(case.name, listOfNotNull(case.help), compose.textsOf("no-proof"))
        val offers = case.offers.flatMap {
            when (it) {
                "google" -> listOf(google)
                "password" -> listOf(password, "account-password")
                else -> listOf("change-way")
            }
        }
        assertOffers(*offers.toTypedArray(), always)
    }

    @Test
    fun signingInAgainOffersWhatTheAccountHas() {
        for (case in cases) {
            signedIn(case.providers, case.googleHere, case.email)
            openReauth()
            check(case, "reauth-message", case.reauth, "google-sign-in", "sign-in", "forget-account")
        }
    }

    @Test
    fun withdrawingOffersWhatTheAccountHas() {
        for (case in cases) {
            signedIn(case.providers, case.googleHere, case.email)
            openWithdraw()
            check(case, "withdraw-reauth", case.withdraw, "withdraw-google", "withdraw-confirm", "withdraw-cancel")
            compose.awaitText("withdraw-reauth-warning", "확인하면 이 계정의 기록과 사진이 바로 지워지고 되돌릴 수 없어요.")
            compose.tap("withdraw-cancel")
            compose.awaitTag("sign-out")
            assertEquals(case.name, emptyList<String>(), sent.toList())
        }
    }

    /** What the account signs in with is known where it is needed most: with no connection and after the session ended. */
    @Test
    fun theWayIsKnownOfflineAndOnceTheSessionHasEnded() {
        signedIn(GOOGLE)
        offline = true
        restart { store ->
            val session = JSONObject(store.read("session")!!).put("expiresAt", "2026-12-01T00:00:00Z")
            store.write("session", session.toString())
        }
        compose.openAccount()
        compose.awaitTag("account-offline")
        compose.openWithdrawal()
        compose.awaitText("withdraw-reauth", "인터넷에 연결한 뒤 지금 로그인한 Google 계정을 골라 주세요.")
        assertOffers("withdraw-google", "withdraw-cancel")
        compose.tap("withdraw-google")
        compose.awaitText("account-message", "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT")

        offline = false
        restart() // the refresh is refused now
        compose.openAccount()
        compose.awaitText("reauth-message", "기존에 쓰던 Google 계정을 골라 주세요. $KEPT")
        assertOffers("google-sign-in", "forget-account")
        restart()
        compose.openAccount()
        compose.awaitText("reauth-message", "기존에 쓰던 Google 계정을 골라 주세요. $KEPT")
    }

    @Test
    fun aSessionOfTheVersionBeforeKeepsBothWaysUntilTheServerSaysMore() {
        signedIn(GOOGLE)
        offline = true
        restart { it.asStoredBefore() }
        openWithdraw()
        compose.awaitText("withdraw-reauth", "Google로 로그인했다면 지금 로그인한 Google 계정을 골라 주세요.")
        assertOffers("withdraw-google", "withdraw-cancel", "change-way")

        restart { it.asStoredBefore(expired = true) }
        openWithdraw()
        assertOffers("withdraw-google", "withdraw-cancel", "change-way")

        offline = false
        restart()
        compose.openAccount()
        compose.awaitText("reauth-message", "Google로 로그인해 왔다면 기존에 쓰던 Google 계정을 골라 주세요. $KEPT")
        assertOffers("google-sign-in", "forget-account", "change-way")
        compose.tap("google-sign-in")
        compose.awaitSignedIn(EMAIL)
        assertEquals(SignInMethods.Google, (accounts.state.value as AccountState.SignedIn).methods)
        openWithdraw()
        compose.awaitText("withdraw-reauth", "인터넷에 연결한 뒤 지금 로그인한 Google 계정을 골라 주세요.")
        assertOffers("withdraw-google", "withdraw-cancel")
    }

    @Test
    fun whateverGoesWrongWithGoogleSaysWhatAndChangesNothing() {
        signedIn(GOOGLE)
        val marker = {
            runBlocking { KeystoreSecretStore(context).read("reauth") }
        }
        val answers = listOf<Pair<() -> Unit, Pair<String, String>>>(
            { google.result = GoogleIdResult.Canceled } to
                ("Google 로그인을 취소했어요. $KEPT" to "Google 계정 선택을 취소했어요. 탈퇴하지 않았어요."),
            { google.result = GoogleIdResult.NoAccount } to
                ("이 기기에서 쓸 Google 계정이 없어요. 기기에 Google 계정을 추가한 뒤 다시 시도해 주세요." to
                    "이 기기에서 쓸 Google 계정이 없어요. 기기에 Google 계정을 추가한 뒤 다시 시도해 주세요. 탈퇴하지 않았어요."),
            { google.result = GoogleIdResult.Failed } to
                ("Google로 로그인하지 못했어요. 다시 시도해 주세요. $KEPT" to "Google 계정을 확인하지 못했어요. 탈퇴하지 않았어요. 다시 시도해 주세요."),
            { google.result = GoogleIdResult.Token("other-google-account", "raw-nonce") } to
                ("다른 계정이에요. 전에 쓰던 계정으로 다시 로그인해 주세요. $KEPT" to "다른 계정이라 탈퇴하지 않았어요. 지금 로그인한 계정으로 다시 확인해 주세요."),
        )
        openWithdraw()
        for ((prepare, words) in answers) {
            prepare()
            compose.tap("withdraw-google")
            compose.awaitText("account-message", words.second)
            compose.awaitText("withdraw-google", "Google 계정 확인하고 탈퇴")
        }
        assertEquals("only the other account's session, which is ended", listOf("id_token", "logout"), sent.toList())
        assertEquals(USER, (accounts.state.value as AccountState.SignedIn).userId)
        compose.tap("withdraw-cancel")
        compose.awaitTag("sign-out")
        compose.tap("back")

        openReauth()
        val waiting = marker()
        for ((prepare, words) in answers) {
            prepare()
            compose.tap("google-sign-in")
            compose.awaitText("account-message", words.first)
            compose.awaitGone("google-status")
        }
        assertEquals(waiting, marker())
        assertEquals(listOf("id_token", "logout"), sent.toList())
        google.result = GoogleIdResult.Token("google-id-token", "raw-nonce")
        compose.tap("google-sign-in")
        compose.awaitSignedIn(EMAIL)
    }

    /** Google's own look stays while the request runs, so the page says what goes on above the button. */
    @Test
    fun theGoogleButtonKeepsItsNameWhileItWaits() {
        signedIn(GOOGLE)
        openReauth()
        compose.awaitText("google-sign-in", "Google 계정으로 로그인")
        val button = compose.onNodeWithTag("google-sign-in")
        button.assertTextEquals("Google 계정으로 로그인").assertIsEnabled().assertHeightIsAtLeast(48.dp)
        val spoken = button.fetchSemanticsNode().config
        assertEquals(Role.Button, spoken.getOrNull(SemanticsProperties.Role))
        assertNull("the mark says nothing of its own", spoken.getOrNull(SemanticsProperties.ContentDescription))

        val gate = CompletableDeferred<Unit>().also { google.gate = it }
        compose.tap("google-sign-in")
        compose.awaitText("google-status", "Google 계정 확인 중")
        button.assertTextEquals("Google 계정으로 로그인").assertIsNotEnabled()
        compose.onNodeWithTag("forget-account").assertIsNotEnabled()

        scenario!!.recreate() // the request ends with the activity
        compose.awaitText("account-message", "Google 로그인이 중단됐어요. 다시 시도해 주세요. $KEPT")
        google.gate = null
        gate.complete(Unit)
        compose.tap("google-sign-in")
        compose.awaitSignedIn(EMAIL)
    }

    @Test
    fun changingTheWayStartsEmptyAndOnlyThePasswordOpensTheKeyboard() {
        signedIn(BOTH)
        openReauth()
        compose.awaitText("change-way", "비밀번호로 확인 방식 바꾸기")
        compose.tap("change-way")
        compose.awaitAboveKeyboard(scenario!!, "account-password", "sign-in")
        compose.onNodeWithTag("account-password").assertIsFocused()
        assertFalse("one main button at a time", compose.isShown("google-sign-in"))
        compose.awaitText("reauth-message", "이 계정의 비밀번호를 다시 입력해 주세요. $KEPT")

        compose.onNodeWithTag("account-password").performTextInput("123")
        compose.onNodeWithTag("account-password").performImeAction()
        compose.awaitText("account-password-error", ERROR_PASSWORD)
        assertEquals("a short password asks nobody", emptyList<String>(), sent.toList())

        compose.type("account-password", WRONG_PASSWORD)
        compose.onNodeWithTag("account-password").performImeAction()
        compose.awaitText("account-password-error", "비밀번호가 맞지 않아요. 다시 입력해 주세요. $KEPT")
        awaitKeyboard(open = false)
        compose.awaitWhole("account-password-error")

        compose.tap("change-way")
        compose.awaitTag("google-sign-in")
        assertFalse(compose.isShown("account-password"))
        awaitKeyboard(open = false)
        compose.tap("change-way")
        compose.awaitTag("account-password")
        assertEquals("nothing typed or said comes back", listOf(""), compose.textsOf("account-password"))
        assertFalse(compose.isShown("account-password-error"))

        compose.awaitAboveKeyboard(scenario!!, "account-password", "sign-in")
        scenario!!.recreate()
        compose.awaitTag("account-password") // the way chosen stays over a rotation
        compose.type("account-password", PASSWORD)
        compose.tap("sign-in")
        compose.awaitSignedIn(EMAIL)
    }

    @Test
    fun theKeyboardDoesNotDeleteTheAccount() {
        signedIn(BY_EMAIL)
        openWithdraw()
        compose.type("account-password", PASSWORD)
        awaitKeyboard(open = true)
        compose.onNodeWithTag("account-password").performImeAction()
        awaitKeyboard(open = false)
        compose.awaitText("withdraw-confirm", "비밀번호 확인하고 탈퇴")
        assertEquals(emptyList<String>(), sent.toList())

        compose.type("account-password", WRONG_PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("account-password-error", "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT")
        compose.awaitWhole("account-password-error")
        assertEquals("a refused password is not kept", "", compose.textsOf("account-password").first())
        assertFalse(keyboardOpen())
        assertEquals(listOf("password"), sent.toList())
    }

    /** Until the request goes out, back stops it; the answer that comes later deletes nothing. */
    @Test
    fun leavingWhileItAsksWhoItIsSendsNoDeletion() {
        for (leave in listOf<() -> Unit>({ compose.tap("withdraw-cancel") }, { compose.tap("back") }, { compose.systemBack() })) {
            signedIn(BY_EMAIL)
            openWithdraw()
            val gate = CompletableDeferred<Unit>().also { signInGate = it }
            compose.type("account-password", PASSWORD)
            compose.tap("withdraw-confirm")
            compose.awaitText("withdraw-status", "비밀번호로 본인 확인 중이에요.")
            compose.awaitText("withdraw-confirm", "비밀번호 확인 중")
            assertEquals("", compose.textsOf("account-password").first())
            awaitKeyboard(open = false)
            leave()
            compose.awaitText("snackbar", "본인 확인을 중단했어요. 탈퇴 요청을 보내지 않았어요.")
            compose.awaitTag("sign-out")
            signInGate = null
            gate.complete(Unit)
            Thread.sleep(500)
            assertFalse("no deletion: $sent", "delete" in sent)
            assertTrue(accounts.withdrawals.value.isEmpty())
        }
    }

    /** The session may end on the server while the page asks. It must not take away the way to stop. */
    @Test
    fun theDeletionCanStillBeStoppedWhenTheSessionEndsMeanwhile() {
        signedIn(BY_EMAIL)
        openWithdraw()
        val gate = CompletableDeferred<Unit>().also { signInGate = it }
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitTag("withdraw-status")
        runBlocking {
            accounts.sessionRefused()
            awaitAccount { it is AccountState.ReauthRequired }
        }
        compose.waitForIdle()
        compose.awaitText("withdraw-status", "비밀번호로 본인 확인 중이에요.")
        compose.tap("withdraw-cancel")
        compose.awaitTag("reauth-message")
        signInGate = null
        gate.complete(Unit)
        Thread.sleep(500)
        assertFalse("no deletion: $sent", "delete" in sent)
    }

    /** The records of the account are still on the device; signing out must not leave them there for good. */
    @Test
    fun signingOutWithAnUnknownResultStillTellsAboutTheDeletion() {
        signedIn(BY_EMAIL)
        deletion = null
        openWithdraw()
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitTag("withdraw-check")
        compose.tap("withdraw-back")
        compose.awaitTag("withdrawal-to-check")
        withdrawn = "true"
        compose.tap("sign-out")
        compose.awaitText("account-deleted", MESSAGE_DELETED)
        assertEquals(1, sent.count { it == "delete" })
        compose.tap("deleted-ack")
        compose.awaitSignedOut()
    }

    @Test
    fun aSentDeletionHoldsThePageAlsoOverARotation() {
        signedIn(BOTH)
        openWithdraw()
        compose.tap("change-way")
        compose.awaitAboveKeyboard(scenario!!, "account-password", "withdraw-confirm")
        val gate = CompletableDeferred<Unit>().also { deletionGate = it }
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        repeat(2) {
            compose.awaitText("withdraw-status", "탈퇴 요청을 보냈어요. 지금은 중단할 수 없어요.")
            compose.awaitText("withdraw-confirm", "탈퇴하는 중")
            compose.onNodeWithTag("withdraw-cancel").assertIsNotEnabled()
            compose.onNodeWithTag("withdraw-confirm").assertIsNotEnabled()
            compose.onNodeWithTag("change-way").assertIsNotEnabled()
            compose.onNodeWithTag("account-password").assertIsNotEnabled()
            awaitKeyboard(open = false)
            compose.systemBack()
            compose.tap("back")
            compose.waitForIdle()
            assertTrue(compose.isShown("withdraw-status"))
            assertFalse(compose.isShown("account-password-error"))
            scenario!!.recreate()
        }
        gate.complete(Unit)
        compose.awaitText("account-deleted", MESSAGE_DELETED)
        assertEquals(listOf("password", "delete"), sent.toList())
        compose.tap("deleted-ack")
        compose.awaitSignedOut()
    }

    /** Without an answer nothing but the result is asked for, whatever the user does, until the server says it is deleted. */
    @Test
    fun anUnknownResultIsOnlyLookedUpUntilTheServerKnows() {
        for (case in listOf(BY_EMAIL to true, GOOGLE to false)) { // also where the build could not ask who it is any more
            signedIn(case.first)
            deletion = null
            withdrawn = "false"
            openWithdraw()
            if (case.second) compose.type("account-password", PASSWORD)
            compose.tap(if (case.second) "withdraw-confirm" else "withdraw-google")
            compose.awaitText("withdraw-result", "탈퇴 결과를 아직 확인하지 못했어요.")
            assertEquals(listOf(if (case.second) "password" else "id_token", "delete", "check"), sent.toList())
            sent.clear()
            fun assertOnlyTheResult() {
                compose.awaitText("withdraw-result-text", "인터넷에 연결한 뒤 탈퇴 결과를 확인해 주세요.")
                compose.awaitText("withdraw-result-text-email", EMAIL)
                compose.awaitText("withdraw-by-mail", "지금은 메일로 탈퇴를 요청할 수 없어요.")
                assertOffers()
                assertFalse("no way by mail before it is approved", compose.isShown("withdraw-page"))
            }
            assertOnlyTheResult()
            compose.tap("withdraw-check")
            compose.waitUntil(10_000) { sent.toList() == listOf("check") }
            assertOnlyTheResult()

            compose.tap("withdraw-back")
            compose.awaitText("withdrawal-to-check", "탈퇴 결과 확인이 필요해요.")
            assertFalse("no new withdrawal", compose.isShown("withdraw-open"))
            if (!case.second) LeafdamEnvironment.serverConfig = LeafdamEnvironment.serverConfig.copy(googleWebClientId = "")
            restart()
            compose.openAccount()
            compose.tap("withdraw-open-result")
            assertOnlyTheResult()

            offline = true
            compose.tap("withdraw-check")
            compose.awaitText("withdraw-check", "탈퇴 결과 확인")
            assertOnlyTheResult()
            offline = false

            withdrawn = "true"
            compose.tap("withdraw-check")
            compose.awaitText("account-deleted", MESSAGE_DELETED)
            assertEquals("never sent again", emptySet<String>(), sent.toSet() - "check")
            compose.tap("deleted-ack")
            compose.awaitSignedOut()
            deletion = HttpStatusCode.OK to """{"status":"deleted"}"""
        }
    }

    /** Signing in again stays possible: otherwise an account that was not deleted could not be reached any more. */
    @Test
    fun anUnknownResultIsStillThereAfterTheSessionEndedAndAfterSigningInAgain() {
        signedIn(BY_EMAIL)
        deletion = null
        openWithdraw()
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitTag("withdraw-check")
        compose.tap("withdraw-back")
        compose.awaitTag("withdrawal-to-check")
        compose.tap("back")
        openReauth()
        compose.awaitText("withdrawal-to-check", "앱에서 삭제를 다시 요청하지 않아요. 탈퇴 결과를 확인해 주세요.")
        compose.tap("withdraw-open-result")
        compose.awaitText("withdraw-result", "탈퇴 결과를 아직 확인하지 못했어요.")
        compose.tap("withdraw-back")

        compose.type("account-password", PASSWORD)
        compose.tap("sign-in")
        compose.awaitSignedIn(EMAIL)
        compose.openAccount()
        compose.awaitTag("withdrawal-to-check")
        assertFalse(compose.isShown("withdraw-open"))
        assertFalse("delete" in sent)
    }

    @Test
    fun aRefusedDeletionLeadsBackToTheWarning() {
        signedIn(BY_EMAIL)
        deletion = HttpStatusCode.Forbidden to """{"code":"PT403","message":"reauthentication_required"}"""
        openWithdraw()
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("withdraw-result", "계정을 탈퇴하지 않았어요.")
        compose.awaitText("withdraw-result-text", "탈퇴하려면 삭제 안내를 다시 읽고 본인 확인을 해 주세요.")
        assertOffers()
        compose.tap("withdraw-again")
        compose.awaitText("withdraw-warning", WITHDRAW_WARNING)
        compose.tap("withdraw-dismiss")
        compose.awaitGone("withdraw-warning")
        compose.tap("withdraw-again")
        compose.tap("withdraw-continue")
        compose.awaitTag("withdraw-confirm")
        assertOffers("account-password", "withdraw-confirm", "withdraw-cancel")
        assertEquals("", compose.textsOf("account-password").first())
        assertEquals(listOf("password", "delete"), sent.toList())
        compose.tap("withdraw-cancel")
        compose.awaitTag("withdraw-open")
    }

    /** Only a build that names an approved page shows it. It opens the browser with the bare address and settles nothing. */
    @Test
    fun askingByMailOpensThePublicPageAndChangesNothing() {
        signedIn(BY_EMAIL, mailPage = MAIL_PAGE)
        deletion = null
        openWithdraw()
        compose.type("account-password", PASSWORD)
        compose.tap("withdraw-confirm")
        compose.awaitText("withdraw-by-mail", "메일을 보내도 탈퇴가 완료되지는 않아요. 비밀번호, 인증 코드, 로그인 정보는 보내지 마세요.")
        compose.tap("withdraw-check")
        compose.awaitText("withdraw-result-text", "결과를 다시 확인하거나 메일로 탈퇴를 요청할 수 있어요.")

        val opened = CopyOnWriteArrayList<String>()
        val browser = object : Instrumentation.ActivityMonitor() { // only without arguments does it ask onStartActivity
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened += intent.dataString.orEmpty()
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(browser)
        try {
            compose.tap("withdraw-page")
            compose.waitUntil(10_000) { opened.isNotEmpty() }
        } finally {
            instrumentation.removeMonitor(browser)
        }
        assertEquals(listOf(MAIL_PAGE), opened.toList())
        compose.awaitTag("withdraw-check")
        compose.tap("withdraw-back")
        compose.awaitTag("withdrawal-to-check")
        compose.awaitText("withdraw-page", "탈퇴 요청 페이지 열기")
        assertEquals(1, sent.count { it == "delete" })
    }

    /** With large letters on a narrow phone every action is still there: the ones of the bar above the keyboard, the rest by scrolling. */
    @Test
    fun everyActionIsInReachWithLargeTextAndTheKeyboardOpen() {
        for (scale in listOf(1.5f, 2f)) {
            onSmallScreen(fontScale = scale) {
                for (providers in listOf(BY_EMAIL, BOTH)) {
                    val change = if (providers == BOTH) arrayOf("change-way") else emptyArray()
                    signedIn(providers)
                    openReauth()
                    assertInReach(change, bar = arrayOf("sign-in"), page = change + "forget-account")
                    compose.tap("back")
                    scenario!!.close()

                    signedIn(providers)
                    openWithdraw()
                    assertInReach(change, bar = arrayOf("withdraw-cancel", "withdraw-confirm"), page = change)
                    scenario!!.close()
                }
                signedIn(GOOGLE)
                openReauth()
                for (tag in listOf("google-sign-in", "forget-account")) {
                    compose.node(tag)
                    compose.awaitWhole(tag)
                }
                scenario!!.close()
            }
        }
    }

    private fun assertInReach(change: Array<String>, bar: Array<String>, page: Array<String>) {
        if (change.isNotEmpty()) compose.tap("change-way")
        compose.type("account-password", "123")
        compose.awaitAboveKeyboard(scenario!!, "account-password", *bar)
        compose.tap(bar.last())
        compose.awaitText("account-password-error", ERROR_PASSWORD)
        compose.awaitAboveKeyboard(scenario!!, "account-password-error", *bar)
        for (tag in page) {
            compose.node(tag)
            compose.awaitAboveKeyboard(scenario!!, tag, *bar)
        }
    }
}
