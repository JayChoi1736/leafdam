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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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
    data class SignedIn(
        val userId: String,
        val email: String?,
        val offline: Boolean = false,
        val methods: SignInMethods = SignInMethods.Unknown,
    ) : AccountState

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

/** The account that can be asked who it is: the one signed in, or the one whose session ended. */
val AccountState.knownAccount: ReauthAccount?
    get() = when (this) {
        is AccountState.SignedIn -> ReauthAccount(userId, email, methods)
        is AccountState.ReauthRequired -> account
        AccountState.Loading, AccountState.SignedOut, is AccountState.Deleted -> null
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

    /** The deletion was sent, now or earlier, and no answer says it went through: see [Accounts.withdrawals]. */
    data object DeletionSent : AuthOutcome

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

    private val mutableWithdrawals = MutableStateFlow<Map<String, Withdrawal>>(emptyMap())

    /**
     * Withdrawals under way or without a result, by the id of the account each is for. What an
     * earlier run of the app left without a result is in it before [state] leaves [AccountState.Loading].
     */
    val withdrawals: StateFlow<Map<String, Withdrawal>> = mutableWithdrawals.asStateFlow()
    private val withdrawalStore = Mutex()

    init {
        scope.launch {
            mutableWithdrawals.value = sessions.sentWithdrawals().mapValues { Withdrawal.Unconfirmed(it.value) }
            launch { settleWhileSignedOut() }
            auth.sessionStatus.collect { status -> stateFor(status)?.let { show(it) } }
        }
    }

    /**
     * A known deletion stays until [acknowledgeDeleted] or another sign-in: [settleWhileSignedOut]
     * can have its answer before the sign-out it follows is through.
     */
    private suspend fun show(next: AccountState) {
        mutableState.update { if (next == AccountState.SignedOut && it is AccountState.Deleted) it else next }
        if (next is AccountState.Deleted) closeWithdrawal(next.account.userId)
    }

    private suspend fun closeWithdrawal(userId: String) {
        if (userId !in withdrawals.value) return
        mutableWithdrawals.update { it - userId }
        dropSettledWithdrawals()
    }

    /**
     * Signing out settles no deletion, and the records of a deleted account must leave this device
     * too. So while nobody is signed in, each open result is asked for once, and again on every start.
     */
    private suspend fun settleWhileSignedOut() {
        val open = combine(state, withdrawals) { now, all ->
            if (now == AccountState.SignedOut) all.mapNotNull { (userId, it) -> (it as? Withdrawal.Unconfirmed)?.let { userId to it.sessionId } } else emptyList()
        }
        open.distinctUntilChanged().collect { sent ->
            for ((userId, sessionId) in sent) {
                if (withdrawnOnServer(sessionId) != true) continue
                val account = ReauthAccount(userId, null)
                if (!mutableState.compareAndSet(AccountState.SignedOut, AccountState.Deleted(account))) break
                sessions.markDeleted(account)
                closeWithdrawal(userId)
                break
            }
        }
    }

    /** Null keeps the current state: supabase-kt goes back to Initializing when the app leaves the screen. */
    private suspend fun stateFor(status: SessionStatus): AccountState? = when (status) {
        SessionStatus.Initializing -> null
        is SessionStatus.Authenticated -> status.session.user.let { user ->
            val stored = sessions.current?.takeIf { it.userId == user?.id }
            AccountState.SignedIn(user?.id.orEmpty(), user?.email?.ifEmpty { null }, methods = stored?.methods ?: SignInMethods.Unknown)
        }
        is SessionStatus.RefreshFailure -> sessions.current?.let { AccountState.SignedIn(it.userId, it.email, offline = true, it.methods) }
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
        show(AccountState.SignedOut)
        forgetGoogleChoice(google)
        return AuthOutcome.SignedOut
    }

    /** Leaves re-authentication without signing in again. Local records stay. */
    suspend fun forgetExpiredAccount() {
        sessions.clearReauth()
        if (auth.currentSessionOrNull() == null) show(AccountState.SignedOut)
    }

    /**
     * Deletes the signed-in account on the server at once, with no grace period (docs/withdrawal.md).
     * First the account signs in again (AU-4): with [password] for an email account, else with
     * [google]; another account is refused. Until then the caller may be cancelled or
     * [stopWithdrawal] called, and nothing was asked to be deleted.
     *
     * Then that fresh session asks the server's delete-account function, once: the request is noted
     * on this device before it goes out, goes on when the caller is gone, and while its result is
     * unknown this asks for no other. [withdrawals] says where it stands. Once the server has
     * withdrawn the account, every session of it ends, so this device forgets its session too and
     * shows [AccountState.Deleted]; removing the local records follows that state.
     */
    suspend fun withdraw(password: String?, google: GoogleIdTokens?): AuthOutcome {
        val account = (state.value as? AccountState.SignedIn)?.knownAccount ?: return AuthOutcome.Failed(AuthProblem.Unknown)
        val attempt = Withdrawal.Confirming()
        val last = withdrawals.value[account.userId]
        if (last is Withdrawal.Sent || !move(account.userId, last, attempt)) return AuthOutcome.DeletionSent
        try {
            val fresh = when (val again = signInAgain(account, password, google)) {
                is SignedInAgain.Session -> again
                is SignedInAgain.Refused -> return AuthOutcome.Failed(again.problem)
            }
            val sending = sessionIdOf(fresh.session.accessToken)?.let { Withdrawal.Sending(it) }
            if (sending == null || !move(account.userId, attempt, sending)) {
                scope.launch { revoke(fresh.session) }
                return AuthOutcome.Failed(AuthProblem.Unknown)
            }
            return scope.async { requestDeletion(account, fresh, sending, google) }.await()
        } finally {
            move(account.userId, attempt, null)
        }
    }

    /** Stops the withdrawal of [userId] before it is sent. False when it was sent already: only its answer ends it then. */
    fun stopWithdrawal(userId: String): Boolean = when (val now = withdrawals.value[userId]) {
        is Withdrawal.Confirming -> move(userId, now, null)
        is Withdrawal.Sent -> false
        Withdrawal.Refused, null -> true
    }

    /** The user has seen that the server refused to delete [userId]; the next try starts from the beginning. */
    fun dismissRefusedWithdrawal(userId: String) {
        move(userId, Withdrawal.Refused, null)
    }

    /**
     * Asks the server whether the deletion this device sent for the account went through, and
     * nothing else. If so, that is as good as its answer. False leaves it open: the server says the
     * same about a request it never got and one it is still working on.
     */
    suspend fun checkWithdrawal(google: GoogleIdTokens?): Boolean {
        val account = state.value.knownAccount ?: return false
        val sent = withdrawals.value[account.userId] as? Withdrawal.Unconfirmed ?: return false
        return scope.async { withdrawnOnServer(sent.sessionId) == true && accountDeleted(account, google) }.await()
    }

    /** Moves the withdrawal of [userId] on if it still stands at [from]. Of two callers that want to, one does. */
    private fun move(userId: String, from: Withdrawal?, to: Withdrawal?): Boolean {
        while (true) {
            val all = mutableWithdrawals.value
            if (all[userId] !== from) return false
            if (mutableWithdrawals.compareAndSet(all, if (to == null) all - userId else all + (userId to to))) return true
        }
    }

    private suspend fun storeSentWithdrawals() = withdrawalStore.withLock {
        sessions.keepSentWithdrawals(withdrawals.value.mapNotNull { (userId, it) -> (it as? Withdrawal.Sent)?.let { userId to it.sessionId } }.toMap())
    }

    /** Takes what is settled off the device's note. One that cannot be written only makes a restart ask for a result again. */
    private suspend fun dropSettledWithdrawals() {
        try {
            storeSentWithdrawals()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
    }

    private suspend fun requestDeletion(account: ReauthAccount, fresh: SignedInAgain.Session, sending: Withdrawal.Sending, google: GoogleIdTokens?): AuthOutcome {
        try {
            storeSentWithdrawals()
            auth.importSession(fresh.session, source = fresh.source)
            sessions.clearReauth()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A restart would not know of the request, and could send a second one. So none goes out.
            move(account.userId, sending, null)
            dropSettledWithdrawals()
            return AuthOutcome.Failed(AuthProblem.Unknown)
        }
        val answer = try {
            val response = supabase.httpClient.post("${supabase.supabaseHttpUrl}/functions/v1/delete-account") {
                bearerAuth(fresh.session.accessToken)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            deletionAnswerOf(response.status.value, response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DeletionAnswer.Unclear
        }
        val deleted = answer == DeletionAnswer.Deleted || answer == DeletionAnswer.Unclear && withdrawnOnServer(sending.sessionId) == true
        when {
            answer == DeletionAnswer.Refused -> {
                move(account.userId, sending, Withdrawal.Refused)
                dropSettledWithdrawals()
            }
            deleted && accountDeleted(account, google) -> return AuthOutcome.Deleted
            else -> move(account.userId, sending, Withdrawal.Unconfirmed(sending.sessionId))
        }
        return AuthOutcome.DeletionSent
    }

    private sealed interface SignedInAgain {
        class Session(val session: UserSession, val source: SessionSource) : SignedInAgain

        data class Refused(val problem: AuthProblem) : SignedInAgain
    }

    /** Signs [account] in again without using or storing that session yet; another account's session is ended at once. */
    private suspend fun signInAgain(account: ReauthAccount, password: String?, google: GoogleIdTokens?): SignedInAgain {
        var candidate: UserSession? = null
        try {
            if (password != null) {
                val email = account.email ?: return SignedInAgain.Refused(AuthProblem.WrongCredentials)
                Email.login(supabase, { candidate = it }) {
                    this.email = email
                    this.password = password
                }
            } else {
                val token = when (val result = google?.request()) {
                    is GoogleIdResult.Token -> result
                    GoogleIdResult.Canceled -> return SignedInAgain.Refused(AuthProblem.GoogleCanceled)
                    GoogleIdResult.NoAccount -> return SignedInAgain.Refused(AuthProblem.GoogleNoAccount)
                    GoogleIdResult.Failed, null -> return SignedInAgain.Refused(AuthProblem.GoogleFailed)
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
            return SignedInAgain.Refused(problemOf(e))
        }
        val session = candidate ?: return SignedInAgain.Refused(AuthProblem.Unknown)
        if (session.user?.id != account.userId) {
            scope.launch { revoke(session) }.join()
            return SignedInAgain.Refused(AuthProblem.OtherAccount)
        }
        return SignedInAgain.Session(session, SessionSource.SignIn(if (password != null) Email else IDToken))
    }

    /**
     * The server deleted [account]: remembered first, so a restart still shows it, then the session
     * is dropped on this device only (the server ended it already) without a re-authentication marker.
     * False when it is not this device's account any more: a refused request found out first, or the
     * user signed out ([settleWhileSignedOut]). By now another account may be signed in.
     */
    private suspend fun accountDeleted(account: ReauthAccount, google: GoogleIdTokens?): Boolean {
        if (state.value.knownAccount?.userId != account.userId) return false
        sessions.markDeleted(account)
        sessions.signingOut { auth.clearSession() }
        sessions.clearReauth()
        show(AccountState.Deleted(account))
        forgetGoogleChoice(google)
        return true
    }

    /** The picker's choice is a convenience; what ended the session is done already. */
    private suspend fun forgetGoogleChoice(google: GoogleIdTokens?) {
        try {
            google?.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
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
