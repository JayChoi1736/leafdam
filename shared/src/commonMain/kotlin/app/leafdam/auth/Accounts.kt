package app.leafdam.auth

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.exception.AuthErrorCode
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.auth.exception.AuthWeakPasswordException
import io.github.jan.supabase.auth.providers.Google
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.providers.builtin.IDToken
import io.github.jan.supabase.auth.status.SessionSource
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.logging.LogLevel
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The account as the screens see it. */
sealed interface AccountState {
    /** Reading the stored session. */
    data object Loading : AccountState

    data object SignedOut : AccountState

    /** [offline]: the session needs a refresh and the server cannot be reached; it is kept and retried. */
    data class SignedIn(val userId: String, val email: String?, val offline: Boolean = false) : AccountState

    /**
     * The session ended without the user signing out: it expired or the server revoked it (ACC-02).
     * Local records stay; the app asks [account] to sign in again.
     */
    data class ReauthRequired(val account: ReauthAccount) : AccountState

    /**
     * The server deleted [account] (withdrawal on this or another device, TW-2). Its session is gone
     * and the app removes its records from this device, tells the user, then goes on signed out
     * ([Accounts.acknowledgeDeleted]). Kept across restarts until then.
     */
    data class Deleted(val account: ReauthAccount) : AccountState
}

/** Why a sign-in, sign-up or sign-out did not go through. None of them touches local records (I-5). */
enum class AuthProblem {
    WrongCredentials,
    EmailNotConfirmed,
    AlreadyRegistered,
    WeakPassword,
    TooManyRequests,
    Network,
    Server,

    /** Re-authentication picked an account other than the one whose session ended. */
    OtherAccount,
    GoogleCanceled,
    GoogleNoAccount,
    GoogleFailed,
    Unknown,
}

sealed interface AuthOutcome {
    data object SignedIn : AuthOutcome

    /** Sign-up done; the user confirms the address from the mail, then signs in. */
    data class ConfirmationSent(val email: String) : AuthOutcome

    data object SignedOut : AuthOutcome

    /** The server deleted the account ([Accounts.withdraw]); the state is [AccountState.Deleted]. */
    data object Deleted : AuthOutcome

    data class Failed(val problem: AuthProblem) : AuthOutcome
}

/** The Google account picker's answer. [Token.rawNonce] goes to the server, its SHA-256 went to Google. */
sealed interface GoogleIdResult {
    class Token(val idToken: String, val rawNonce: String) : GoogleIdResult {
        override fun toString() = "Token(<redacted>)"
    }

    data object Canceled : GoogleIdResult

    data object NoAccount : GoogleIdResult

    data object Failed : GoogleIdResult
}

/** Google sign-in on the platform (Android: Credential Manager). */
interface GoogleIdTokens {
    /** Shows the account picker and returns a Google ID token bound to a fresh nonce. */
    suspend fun request(): GoogleIdResult

    /** Forgets the picked account after sign-out, so the next sign-in shows the picker again. */
    suspend fun clear()
}

/**
 * Sign-up, sign-in, sign-out and session restore against the Supabase server in [config]
 * (docs/auth-client.md). The session lives in [secrets]; supabase-kt refreshes it while the app runs.
 * Nothing here reads or writes local records. [httpEngine] is for tests; null uses the platform engine.
 */
class Accounts(
    val config: ServerConfig,
    secrets: SecretStore,
    httpEngine: HttpClientEngine? = null,
    lifecycleCallbacks: Boolean = true,
) {
    init {
        require(config.remoteEnabled) { "server not configured" }
    }

    private val sessions = StoredSessions(secrets)

    /** Auth, PostgREST and Storage for this server; later sync and photo code use the same session. */
    val supabase: SupabaseClient = createSupabaseClient(config.url, config.anonKey) {
        // Debug logs print sessions; nothing from the client goes to the log (I-4).
        defaultLogLevel = LogLevel.NONE
        httpEngine?.let { this.httpEngine = it }
        install(Auth) {
            sessionManager = sessions
            codeVerifierCache = MemoryCodeVerifierCache() // no PKCE flows; keeps the default store unused
            enableLifecycleCallbacks = lifecycleCallbacks
        }
        install(Postgrest)
        install(Storage)
    }

    private val auth = supabase.auth
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableState = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = mutableState.asStateFlow()

    init {
        scope.launch {
            auth.sessionStatus.collect { status -> stateFor(status)?.let { mutableState.value = it } }
        }
    }

    /** Null keeps the current state: supabase-kt goes back to Initializing when the app leaves the screen. */
    private suspend fun stateFor(status: SessionStatus): AccountState? = when (status) {
        SessionStatus.Initializing -> null
        is SessionStatus.Authenticated -> status.session.user.let { AccountState.SignedIn(it?.id.orEmpty(), it?.email) }
        is SessionStatus.RefreshFailure -> sessions.current?.let { AccountState.SignedIn(it.userId, it.email, offline = true) }
        is SessionStatus.NotAuthenticated -> sessions.deleted()?.let { AccountState.Deleted(it) } ?: endedState()
    }

    /**
     * The session ended without a sign-out. A refused refresh looks the same whether the account
     * signed out everywhere or was deleted, so the server is asked whether the ended session was
     * the account's when it was deleted (rpc/session_withdrawn, TW-2). Without an answer the device
     * waits to sign in again and asks again on the next start.
     */
    private suspend fun endedState(): AccountState {
        val account = sessions.reauth() ?: return AccountState.SignedOut
        val sessionId = sessions.reauthSessionId() ?: return AccountState.ReauthRequired(account)
        if (withdrawnOnServer(sessionId) != true) return AccountState.ReauthRequired(account)
        sessions.markDeleted(account)
        sessions.clearReauth()
        return AccountState.Deleted(account)
    }

    /** Whether session [sessionId] was live when its account was deleted; null without an answer. */
    private suspend fun withdrawnOnServer(sessionId: String): Boolean? = try {
        // No session goes with it: the session ended, and the id alone is what the device knows.
        val response = supabase.httpClient.post("${supabase.supabaseHttpUrl}/rest/v1/rpc/session_withdrawn") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("session_id", sessionId) }.toString())
        }
        if (response.status.isSuccess()) response.bodyAsText().trim().toBooleanStrictOrNull() else null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Waits until the stored session has been read. */
    suspend fun awaitReady(): AccountState = state.first { it != AccountState.Loading }

    suspend fun signUp(email: String, password: String): AuthOutcome = attempt {
        // Confirmations are on (supabase/config.toml), so sign-up gives no session.
        admit(SessionSource.SignUp(Email)) { take ->
            Email.signUp(supabase, take) {
                this.email = email
                this.password = password
            }
        } ?: AuthOutcome.ConfirmationSent(email)
    }

    suspend fun signIn(email: String, password: String): AuthOutcome = attempt {
        admit(SessionSource.SignIn(Email)) { take ->
            Email.login(supabase, take) {
                this.email = email
                this.password = password
            }
        } ?: AuthOutcome.Failed(AuthProblem.Unknown)
    }

    suspend fun signInWithGoogle(google: GoogleIdTokens): AuthOutcome = when (val result = google.request()) {
        GoogleIdResult.Canceled -> AuthOutcome.Failed(AuthProblem.GoogleCanceled)
        GoogleIdResult.NoAccount -> AuthOutcome.Failed(AuthProblem.GoogleNoAccount)
        GoogleIdResult.Failed -> AuthOutcome.Failed(AuthProblem.GoogleFailed)
        is GoogleIdResult.Token -> attempt {
            admit(SessionSource.SignIn(IDToken)) { take ->
                IDToken.login(supabase, take) {
                    idToken = result.idToken
                    provider = Google
                    nonce = result.rawNonce
                }
            } ?: AuthOutcome.Failed(AuthProblem.Unknown)
        }
    }

    /**
     * Ends this device's session (server scope `local`) and forgets the Google account choice. Without
     * a connection the server cannot be told; the device drops its tokens anyway, so it signs out.
     */
    suspend fun signOut(google: GoogleIdTokens? = null): AuthOutcome {
        sessions.signingOut { endSession() }
        sessions.clearReauth()
        mutableState.value = AccountState.SignedOut
        try {
            google?.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The picker state is a convenience; the session is already gone.
        }
        return AuthOutcome.SignedOut
    }

    /** Leaves re-authentication without signing in again. Local records stay. */
    suspend fun forgetExpiredAccount() {
        sessions.clearReauth()
        if (auth.currentSessionOrNull() == null) mutableState.value = AccountState.SignedOut
    }

    /**
     * Deletes the signed-in account on the server at once, with no grace period (docs/withdrawal.md).
     * First the account signs in again (AU-4): with [password] for an email account, else with
     * [google]; another account is refused. That fresh session asks the server's delete-account
     * function to delete it. Once the server has withdrawn the account, every session of it ends, so
     * this device forgets its session too and shows [AccountState.Deleted]; removing the local
     * records follows that state. Anything that fails before then changes nothing, here or on the
     * server. When the answer is lost, the device asks whether the deletion went through.
     */
    suspend fun withdraw(password: String?, google: GoogleIdTokens?): AuthOutcome {
        val signedIn = state.value as? AccountState.SignedIn ?: return AuthOutcome.Failed(AuthProblem.Unknown)
        val account = ReauthAccount(signedIn.userId, signedIn.email)
        val fresh = when (val again = reauthenticate(account, password, google)) {
            is Reauthenticated.Session -> again.session
            is Reauthenticated.Refused -> return AuthOutcome.Failed(again.problem)
        }
        val answer = try {
            val response = supabase.httpClient.post("${supabase.supabaseHttpUrl}/functions/v1/delete-account") {
                bearerAuth(fresh.accessToken)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            response.status.value to response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val deleted = when {
            answer == null -> sessionIdOf(fresh.accessToken)?.let { withdrawnOnServer(it) } == true
            answer.first == 200 || answer.first == 202 -> true
            else -> answer.first == 401 && "account_deleted" in answer.second
        }
        if (!deleted) {
            return AuthOutcome.Failed(
                when {
                    answer == null -> AuthProblem.Network
                    answer.first == 429 -> AuthProblem.TooManyRequests
                    answer.first >= 500 -> AuthProblem.Server
                    else -> AuthProblem.Unknown
                },
            )
        }
        accountDeleted(account)
        try {
            google?.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The picker state is a convenience; the account is already gone.
        }
        return AuthOutcome.Deleted
    }

    private sealed interface Reauthenticated {
        class Session(val session: UserSession) : Reauthenticated

        data class Refused(val problem: AuthProblem) : Reauthenticated
    }

    /** Signs [account] in again and makes that session the client's; another account's session is ended at once. */
    private suspend fun reauthenticate(account: ReauthAccount, password: String?, google: GoogleIdTokens?): Reauthenticated {
        var candidate: UserSession? = null
        val source = SessionSource.SignIn(if (password != null) Email else IDToken)
        try {
            if (password != null) {
                val email = account.email ?: return Reauthenticated.Refused(AuthProblem.WrongCredentials)
                Email.login(supabase, { candidate = it }) {
                    this.email = email
                    this.password = password
                }
            } else {
                val token = when (val result = google?.request()) {
                    is GoogleIdResult.Token -> result
                    GoogleIdResult.Canceled -> return Reauthenticated.Refused(AuthProblem.GoogleCanceled)
                    GoogleIdResult.NoAccount -> return Reauthenticated.Refused(AuthProblem.GoogleNoAccount)
                    GoogleIdResult.Failed, null -> return Reauthenticated.Refused(AuthProblem.GoogleFailed)
                }
                IDToken.login(supabase, { candidate = it }) {
                    idToken = token.idToken
                    provider = Google
                    nonce = token.rawNonce
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Reauthenticated.Refused(problemOf(e))
        }
        val session = candidate ?: return Reauthenticated.Refused(AuthProblem.Unknown)
        if (session.user?.id != account.userId) {
            scope.launch { revoke(session) }.join()
            return Reauthenticated.Refused(AuthProblem.OtherAccount)
        }
        auth.importSession(session, source = source)
        return Reauthenticated.Session(session)
    }

    /**
     * The server deleted [account]: remembered first, so a restart still shows it, then the session
     * is dropped on this device only (the server ended it already) without a re-authentication marker.
     */
    private suspend fun accountDeleted(account: ReauthAccount) {
        sessions.markDeleted(account)
        sessions.signingOut { auth.clearSession() }
        sessions.clearReauth()
        mutableState.value = AccountState.Deleted(account)
    }

    /** The user has seen that the account was deleted, and its records left this device; the app goes on signed out. */
    suspend fun acknowledgeDeleted() {
        sessions.clearDeleted()
        if (auth.currentSessionOrNull() == null) mutableState.value = AccountState.SignedOut
    }

    private val refusals = Mutex()

    /**
     * The server refused the client's session on a request (HTTP 401): it ended on another device,
     * or its account was deleted (TW-1). Refreshes now instead of at the token's expiry. A refused
     * refresh ends the session as supabase-kt does on its own refresh, which leads to
     * [AccountState.Deleted] or [AccountState.ReauthRequired]; without a connection nothing changes.
     */
    suspend fun sessionRefused() {
        refusals.withLock {
            if (auth.currentSessionOrNull() == null) return
            try {
                auth.refreshCurrentSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestException) {
                if (e.statusCode < 500) auth.clearSession()
            } catch (e: Exception) {
                // No answer: the next refusal or the automatic refresh tries again.
            }
        }
    }

    suspend fun close() {
        scope.cancel()
        supabase.close()
    }

    private suspend fun endSession() {
        try {
            auth.signOut()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            auth.clearSession() // network or server error: supabase-kt keeps the session, the user wanted it gone
        }
    }

    /**
     * Runs [request], which hands the server's new session to `take`, and lets that session in only
     * if it may become this device's session. While the device waits for one account to sign in
     * again (ACC-02), another account's session is ended on the server and is never saved, made the
     * client's session or shown. Null when the server answered without a session.
     */
    private suspend fun admit(
        source: SessionSource,
        request: suspend (take: suspend (UserSession) -> Unit) -> Unit,
    ): AuthOutcome? {
        var candidate: UserSession? = null
        request { candidate = it }
        val session = candidate ?: return null
        val expected = sessions.reauth()
        if (expected != null && session.user?.id != expected.userId) {
            // In this object's scope: leaving the screen must not leave that session open on the server.
            scope.launch { revoke(session) }.join()
            return AuthOutcome.Failed(AuthProblem.OtherAccount)
        }
        auth.importSession(session, source = source)
        sessions.clearReauth()
        return AuthOutcome.SignedIn
    }

    /** Ends [session] on the server (scope `local`) without importing it. Its tokens were only in memory. */
    private suspend fun revoke(session: UserSession) {
        try {
            supabase.httpClient.post(auth.resolveUrl("logout")) {
                bearerAuth(session.accessToken)
                parameter("scope", "local")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Offline: the device drops the tokens anyway; the server session expires unused.
        }
    }

    private suspend fun attempt(block: suspend () -> AuthOutcome): AuthOutcome = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AuthOutcome.Failed(problemOf(e))
    }
}

/** Maps a supabase-kt failure to what the user is told. Messages of exceptions are never shown. */
internal fun problemOf(e: Throwable): AuthProblem = when (e) {
    is AuthWeakPasswordException -> AuthProblem.WeakPassword
    is AuthRestException -> when (e.errorCode) {
        AuthErrorCode.InvalidCredentials -> AuthProblem.WrongCredentials
        AuthErrorCode.EmailNotConfirmed -> AuthProblem.EmailNotConfirmed
        AuthErrorCode.UserAlreadyExists, AuthErrorCode.EmailExists -> AuthProblem.AlreadyRegistered
        AuthErrorCode.WeakPassword -> AuthProblem.WeakPassword
        AuthErrorCode.OverRequestRateLimit, AuthErrorCode.OverEmailSendRateLimit -> AuthProblem.TooManyRequests
        else -> statusProblem(e.statusCode)
    }
    is RestException -> statusProblem(e.statusCode)
    is IOException -> AuthProblem.Network // HttpRequestException and request timeouts
    else -> AuthProblem.Unknown
}

private fun statusProblem(status: Int): AuthProblem = when {
    status == 429 -> AuthProblem.TooManyRequests
    status >= 500 -> AuthProblem.Server
    else -> AuthProblem.Unknown
}
