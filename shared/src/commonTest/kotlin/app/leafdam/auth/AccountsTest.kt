package app.leafdam.auth

import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException

/** In-memory [SecretStore]; survives a simulated restart because tests keep the same instance. */
class MemorySecrets : SecretStore {
    val values = mutableMapOf<String, String>()

    /** Every value ever written, so a test can tell that a session never reached the store, even briefly. */
    val written = MutableStateFlow<List<String>>(emptyList())

    override suspend fun read(name: String): String? = values[name]

    /** Set to have the store fail for a name, as when the device has no room left. */
    var refuses: String? = null

    override suspend fun write(name: String, value: String) {
        if (name == refuses) throw IOException("no room")
        values[name] = value
        written.update { it + value }
    }

    /** Runs before a value is deleted, so a test can hold the caller there. */
    var beforeDelete: suspend (String) -> Unit = {}

    override suspend fun delete(name: String) {
        beforeDelete(name)
        values.remove(name)
    }
}

internal class Seen(val path: String, val grantType: String?, val body: String, val authorization: String?)

/** A fake Supabase Auth server. [handler] answers each request; throwing IOException means no network. */
internal class FakeServer(
    var handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { error("unexpected ${it.url}") },
) {
    val seen = MutableStateFlow<List<Seen>>(emptyList())
    val engine = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        seen.update {
            it + Seen(request.url.encodedPath, request.url.parameters["grant_type"], body, request.headers[HttpHeaders.Authorization])
        }
        handler(request)
    }
    val paths get() = seen.value.map { it.path + (it.grantType?.let { g -> "?$g" } ?: "") }
}

internal val config = ServerConfig("http://127.0.0.1:54321", "test-anon-key", "")

/** A Supabase-shaped access token of [userId]; [sessionId] goes into `session_id` when given. */
internal fun jwt(userId: String, sessionId: String? = null): String {
    val header = Base64.UrlSafe.encode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray()).trimEnd('=')
    val session = sessionId?.let { ""","session_id":"$it"""" }.orEmpty()
    val payload = Base64.UrlSafe.encode("""{"sub":"$userId","role":"authenticated"$session}""".encodeToByteArray()).trimEnd('=')
    return "$header.$payload.c2ln"
}

/** [providers] are the sign-in methods the server lists, in both places it does; null leaves them out. */
internal fun userJson(userId: String, email: String, providers: List<String>? = null): String {
    val identities = providers?.joinToString(",") {
        """{"id":"$it-$userId","identity_id":"$it-$userId","user_id":"$userId","identity_data":{},"provider":"$it","last_sign_in_at":"2026-12-01T00:00:00Z","created_at":"2026-12-01T00:00:00Z","updated_at":"2026-12-01T00:00:00Z"}"""
    }
    val methods = providers?.let { ""","app_metadata":{"provider":"${it.first()}","providers":[${it.joinToString(",") { p -> "\"$p\"" }}]},"identities":[$identities]""" }.orEmpty()
    return """{"id":"$userId","aud":"authenticated","role":"authenticated","email":"$email"$methods}"""
}

internal fun sessionJson(
    userId: String,
    email: String,
    refresh: String = "refresh-$userId",
    sessionId: String? = null,
    providers: List<String>? = null,
) =
    """{"access_token":"${jwt(userId, sessionId)}","token_type":"bearer","expires_in":3600,"refresh_token":"$refresh","user":${userJson(userId, email, providers)}}"""

/** A stored session whose access token expired an hour ago, so the client refreshes it at once. */
internal fun expiredStoredSession(userId: String, email: String, sessionId: String? = null): String = sessionJson.encodeToString(
    UserSession.serializer(),
    UserSession(
        accessToken = jwt(userId, sessionId),
        refreshToken = "refresh-$userId",
        expiresIn = 3600,
        tokenType = "bearer",
        user = UserInfo(aud = "authenticated", id = userId, email = email),
        expiresAt = Clock.System.now() - 1.hours,
    ),
)

internal fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

internal fun MockRequestHandleScope.authError(code: String, status: HttpStatusCode = HttpStatusCode.BadRequest) =
    json("""{"code":${status.value},"error_code":"$code","msg":"$code"}""", status)

internal const val A = "11111111-1111-1111-1111-111111111111"
internal const val B = "22222222-2222-2222-2222-222222222222"

/** Real time: supabase-kt runs its own coroutines on Dispatchers.Default. */
internal fun realTime(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { withTimeout(20_000) { block() } } }

internal suspend fun Accounts.awaitState(predicate: (AccountState) -> Boolean): AccountState = state.first(predicate)

/** Runs [block] and returns every state the screens could have seen meanwhile (an unconfined collector). */
internal suspend fun Accounts.statesDuring(block: suspend () -> Unit): List<AccountState> = coroutineScope {
    val seen = MutableStateFlow<List<AccountState>>(emptyList())
    val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        state.collect { s -> seen.update { it + s } }
    }
    block()
    collector.cancel()
    seen.value
}

internal val reauthA = AccountState.ReauthRequired(ReauthAccount(A, "a@example.com"))

class AccountsTest {
    private val secrets = MemorySecrets()
    private val server = FakeServer()

    private fun accounts() = Accounts(config, secrets, server.engine, lifecycleCallbacks = false)

    /** A's stored session was refused a refresh, so the device waits for A to sign in again. */
    private suspend fun waitingForA(): Accounts {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com")
        server.handler = { authError("refresh_token_not_found") }
        val accounts = accounts()
        assertEquals(reauthA, accounts.awaitReady())
        return accounts
    }

    /** What the device holds while it waits for A: only the re-authentication marker, no session. */
    private fun assertOnlyWaitingForA(accounts: Accounts) {
        assertEquals(reauthA, accounts.state.value)
        assertNull(accounts.supabase.auth.currentSessionOrNull(), "no session is active in the client")
        assertEquals(mapOf(StoredSessions.REAUTH to "$A\na@example.com\n\nUnknown"), secrets.values)
    }

    @Test
    fun signInStoresTheSessionAndARestartRestoresItWithoutTheNetwork() = realTime {
        server.handler = { json(sessionJson(A, "a@example.com")) }
        val first = accounts()
        assertEquals(AccountState.SignedOut, first.awaitReady())

        assertEquals(AuthOutcome.SignedIn, first.signIn("a@example.com", "secret1"))
        assertEquals(AccountState.SignedIn(A, "a@example.com"), first.awaitState { it is AccountState.SignedIn })
        assertEquals(listOf("/auth/v1/token?password"), server.paths)
        val stored = assertNotNull(secrets.values[StoredSessions.SESSION])
        assertTrue("refresh-$A" in stored)
        first.close()

        val restarted = accounts()
        assertEquals(AccountState.SignedIn(A, "a@example.com"), restarted.awaitReady())
        assertEquals(1, server.seen.value.size, "restoring a valid session sends nothing")
        restarted.close()
    }

    @Test
    fun wrongPasswordLeavesTheDeviceSignedOutWithNothingStored() = realTime {
        server.handler = { authError("invalid_credentials") }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.Failed(AuthProblem.WrongCredentials), accounts.signIn("a@example.com", "wrong-1"))
        assertEquals(AccountState.SignedOut, accounts.state.value)
        assertTrue(secrets.values.isEmpty())
        accounts.close()
    }

    @Test
    fun unconfirmedEmailIsToldApart() = realTime {
        server.handler = { authError("email_not_confirmed") }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.Failed(AuthProblem.EmailNotConfirmed), accounts.signIn("a@example.com", "secret1"))
        accounts.close()
    }

    @Test
    fun noNetworkAndServerErrorsAreReportedAndStoreNothing() = realTime {
        server.handler = { throw IOException("offline") }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.Failed(AuthProblem.Network), accounts.signIn("a@example.com", "secret1"))
        assertEquals(AuthOutcome.Failed(AuthProblem.Network), accounts.signUp("a@example.com", "secret1"))
        server.handler = { json("""{"message":"boom"}""", HttpStatusCode.InternalServerError) }
        assertEquals(AuthOutcome.Failed(AuthProblem.Server), accounts.signIn("a@example.com", "secret1"))
        server.handler = { authError("over_request_rate_limit", HttpStatusCode.TooManyRequests) }
        assertEquals(AuthOutcome.Failed(AuthProblem.TooManyRequests), accounts.signIn("a@example.com", "secret1"))
        assertEquals(AccountState.SignedOut, accounts.state.value)
        assertTrue(secrets.values.isEmpty())
        accounts.close()
    }

    @Test
    fun signUpWithConfirmationsGivesNoSessionUntilTheMailIsConfirmed() = realTime {
        server.handler = { json(userJson(A, "a@example.com")) }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.ConfirmationSent("a@example.com"), accounts.signUp("a@example.com", "secret1"))
        val request = server.seen.value.single()
        assertEquals("/auth/v1/signup", request.path)
        assertTrue("\"email\":\"a@example.com\"" in request.body && "\"password\":\"secret1\"" in request.body)
        assertEquals(AccountState.SignedOut, accounts.state.value)
        assertTrue(secrets.values.isEmpty())

        server.handler = { authError("weak_password", HttpStatusCode.UnprocessableEntity) }
        assertEquals(AuthOutcome.Failed(AuthProblem.WeakPassword), accounts.signUp("a@example.com", "123456"))
        accounts.close()
    }

    @Test
    fun aSessionTheServerRefusesToRefreshAsksTheSameAccountToSignInAgain() = realTime {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com")
        server.handler = { authError("refresh_token_not_found") }
        val accounts = accounts()
        assertEquals(AccountState.ReauthRequired(ReauthAccount(A, "a@example.com")), accounts.awaitReady())
        assertEquals(listOf("/auth/v1/token?refresh_token"), server.paths)
        assertNull(secrets.values[StoredSessions.SESSION], "the refused session is gone")
        accounts.close()

        val restarted = accounts()
        assertEquals(AccountState.ReauthRequired(ReauthAccount(A, "a@example.com")), restarted.awaitReady())

        // Signing in again as A ends re-authentication for good.
        server.handler = { json(sessionJson(A, "a@example.com", refresh = "refresh-new")) }
        assertEquals(AuthOutcome.SignedIn, restarted.signIn("a@example.com", "secret1"))
        assertEquals(AccountState.SignedIn(A, "a@example.com"), restarted.awaitState { it is AccountState.SignedIn })
        assertNull(secrets.values[StoredSessions.REAUTH])
        restarted.close()
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts().awaitReady())
    }

    @Test
    fun reAuthenticatingAsAnotherAccountIsRefusedBeforeItsSessionIsUsedOrStored() = realTime {
        val accounts = waitingForA()
        server.handler = { request ->
            if (request.url.encodedPath.endsWith("/logout")) respond("", HttpStatusCode.NoContent) else json(sessionJson(B, "b@example.com"))
        }
        val states = accounts.statesDuring {
            assertEquals(AuthOutcome.Failed(AuthProblem.OtherAccount), accounts.signIn("b@example.com", "secret1"))
            assertEquals(
                AuthOutcome.Failed(AuthProblem.OtherAccount),
                accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.Token("google-id-token", "raw-nonce"))),
            )
            // With confirmations off a sign-up answers with a session; it is checked the same way.
            assertEquals(AuthOutcome.Failed(AuthProblem.OtherAccount), accounts.signUp("b@example.com", "secret1"))
        }
        assertEquals(listOf<AccountState>(reauthA), states.distinct(), "B is never shown as signed in")
        assertOnlyWaitingForA(accounts)
        assertTrue(secrets.written.value.none { B in it }, "B's session never reached the device store")
        val logouts = server.seen.value.filter { it.path == "/auth/v1/logout" }
        assertEquals(List(3) { "Bearer ${jwt(B)}" }, logouts.map { it.authorization }, "each B session is ended on the server")
        accounts.close()
        assertEquals(reauthA, accounts().awaitReady())
    }

    @Test
    fun anotherAccountStaysOutWhileItsRefusalIsSlowOrCanceled() = realTime {
        val accounts = waitingForA()
        val logoutAnswered = CompletableDeferred<Unit>()
        val logoutDone = CompletableDeferred<String?>()
        server.handler = { request ->
            if (request.url.encodedPath.endsWith("/logout")) {
                logoutAnswered.await()
                logoutDone.complete(request.headers[HttpHeaders.Authorization])
                respond("", HttpStatusCode.NoContent)
            } else {
                json(sessionJson(B, "b@example.com"))
            }
        }
        val states = accounts.statesDuring {
            coroutineScope {
                val signIn = launch { accounts.signIn("b@example.com", "secret1") }
                server.seen.first { seen -> seen.any { it.path == "/auth/v1/logout" } }
                // The server gave B a session and the device is still ending it there.
                assertOnlyWaitingForA(accounts)

                signIn.cancelAndJoin() // the user leaves the screen before the refusal finishes
                assertOnlyWaitingForA(accounts)
                logoutAnswered.complete(Unit)
            }
        }
        assertEquals("Bearer ${jwt(B)}", withTimeout(5_000) { logoutDone.await() }, "B's session is still ended on the server")
        assertEquals(listOf<AccountState>(reauthA), states.distinct(), "B is never shown as signed in")
        assertTrue(secrets.written.value.none { B in it }, "B's session never reached the device store")
        accounts.close()
        assertEquals(reauthA, accounts().awaitReady(), "after a restart the device still waits for A")
    }

    @Test
    fun offlineAtStartKeepsTheSessionAndSaysSo() = realTime {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com")
        server.handler = { throw IOException("offline") }
        val accounts = accounts()
        assertEquals(AccountState.SignedIn(A, "a@example.com", offline = true), accounts.awaitReady())
        assertNotNull(secrets.values[StoredSessions.SESSION], "a network failure never drops the session")
        assertNull(secrets.values[StoredSessions.REAUTH])
        accounts.close()
    }

    @Test
    fun signOutEndsTheSessionOnTheServerAndOnTheDevice() = realTime {
        server.handler = { request ->
            if (request.url.encodedPath.endsWith("/logout")) respond("", HttpStatusCode.NoContent) else json(sessionJson(A, "a@example.com"))
        }
        val google = FakeGoogle(GoogleIdResult.Canceled)
        val accounts = accounts()
        accounts.awaitReady()
        accounts.signIn("a@example.com", "secret1")
        accounts.awaitState { it is AccountState.SignedIn }

        assertEquals(AuthOutcome.SignedOut, accounts.signOut(google))
        assertEquals(AccountState.SignedOut, accounts.state.value)
        val logout = server.seen.value.last()
        assertEquals("/auth/v1/logout", logout.path)
        assertEquals("Bearer ${jwt(A)}", logout.authorization)
        assertTrue(secrets.values.isEmpty(), "no session and no re-auth marker after a chosen sign-out")
        assertEquals(1, google.cleared, "the Google account choice is forgotten (clearCredentialState)")
        accounts.close()
        assertEquals(AccountState.SignedOut, accounts().awaitReady())
    }

    @Test
    fun signOutWithoutNetworkStillSignsOutOnTheDevice() = realTime {
        server.handler = { json(sessionJson(A, "a@example.com")) }
        val accounts = accounts()
        accounts.awaitReady()
        accounts.signIn("a@example.com", "secret1")
        accounts.awaitState { it is AccountState.SignedIn }

        server.handler = { throw IOException("offline") }
        assertEquals(AuthOutcome.SignedOut, accounts.signOut())
        assertEquals(AccountState.SignedOut, accounts.awaitState { it !is AccountState.SignedIn })
        assertTrue(secrets.values.isEmpty())
        accounts.close()
    }

    @Test
    fun googleSendsTheIdTokenAndTheRawNonceToTheServer() = realTime {
        server.handler = { json(sessionJson(A, "a@gmail.com")) }
        val accounts = accounts()
        accounts.awaitReady()
        val outcome = accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.Token("google-id-token", "raw-nonce")))
        assertEquals(AuthOutcome.SignedIn, outcome)
        val request = server.seen.value.single()
        assertEquals("/auth/v1/token", request.path)
        assertEquals("id_token", request.grantType)
        assertTrue("\"id_token\":\"google-id-token\"" in request.body, request.body)
        assertTrue("\"provider\":\"google\"" in request.body, request.body)
        assertTrue("\"nonce\":\"raw-nonce\"" in request.body, request.body)
        assertEquals(AccountState.SignedIn(A, "a@gmail.com"), accounts.awaitState { it is AccountState.SignedIn })
        accounts.close()
    }

    @Test
    fun googleCanceledOrMissingSendsNothing() = realTime {
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.Failed(AuthProblem.GoogleCanceled), accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.Canceled)))
        assertEquals(AuthOutcome.Failed(AuthProblem.GoogleNoAccount), accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.NoAccount)))
        assertEquals(AuthOutcome.Failed(AuthProblem.GoogleFailed), accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.Failed)))
        assertTrue(server.seen.value.isEmpty())
        assertEquals(AccountState.SignedOut, accounts.state.value)
        accounts.close()
    }

    @Test
    fun googleTokenTheServerRejectsIsAFailure() = realTime {
        server.handler = { authError("bad_jwt") }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(
            AuthOutcome.Failed(AuthProblem.Unknown),
            accounts.signInWithGoogle(FakeGoogle(GoogleIdResult.Token("forged", "raw-nonce"))),
        )
        assertTrue(secrets.values.isEmpty())
        accounts.close()
    }

    @Test
    fun dismissingReauthentication() = realTime {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com")
        server.handler = { authError("refresh_token_not_found") }
        val accounts = accounts()
        accounts.awaitReady()
        accounts.forgetExpiredAccount()
        assertEquals(AccountState.SignedOut, accounts.state.value)
        assertTrue(secrets.values.isEmpty())
        accounts.close()
    }

    @Test
    fun anUnreadableStoredSessionStartsSignedOut() = realTime {
        secrets.values[StoredSessions.SESSION] = "not json"
        val accounts = accounts()
        assertEquals(AccountState.SignedOut, accounts.awaitReady())
        assertFalse(StoredSessions.SESSION in secrets.values)
        accounts.close()
    }
}

internal class FakeGoogle(private val result: GoogleIdResult) : GoogleIdTokens {
    var cleared = 0

    override suspend fun request() = result

    override suspend fun clear() {
        cleared++
    }
}
