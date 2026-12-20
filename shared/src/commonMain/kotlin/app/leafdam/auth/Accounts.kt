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
import kotlinx.io.IOException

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
        is SessionStatus.NotAuthenticated -> sessions.reauth()?.let { AccountState.ReauthRequired(it) } ?: AccountState.SignedOut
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
