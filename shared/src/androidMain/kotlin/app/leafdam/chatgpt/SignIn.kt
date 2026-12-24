package app.leafdam.chatgpt

import app.leafdam.auth.SecretStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private const val SIGN_IN_MILLIS = 10 * 60_000L
private const val REFRESH_BEFORE_SECONDS = 120L

/** Refresh answers after which the saved tokens can never work again (errors-and-recovery page). */
private val DEAD_REFRESH = setOf(
    "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
    "refresh_token_invalidated", "refresh_token_reused",
)
private val CLIENT_ID = Regex("[A-Za-z0-9_.\\-]{1,128}")

private const val HOST = "host"
private const val REGISTRATION = "registration"
private const val SESSION = "session"
private const val PENDING = "pending"
private const val STEPS = "steps"

/** Tokens of the signed-in ChatGPT account. toString is overridden so that no log line or crash text can hold them. */
private class Session(
    val clientId: String,
    val email: String?,
    val accessToken: String,
    val refreshToken: String?,
    val expiresAt: Long,
    val scopes: String,
) {
    val planAllowed get() = PLAN_SCOPE in scopes.split(' ')

    fun toJson() = buildJsonObject {
        put("client_id", clientId)
        put("email", email)
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("expires_at", expiresAt)
        put("scopes", scopes)
    }.toString()

    override fun toString() = "Session"

    fun withoutPlan() = Session(clientId, email, accessToken, refreshToken, expiresAt, (scopes.split(' ') - PLAN_SCOPE).joinToString(" "))

    companion object {
        fun fromJson(json: JsonObject): Session? {
            return Session(
                clientId = json.text("client_id") ?: return null,
                email = json.text("email"),
                accessToken = json.text("access_token") ?: return null,
                refreshToken = json.text("refresh_token"),
                expiresAt = json.long("expires_at") ?: return null,
                scopes = json.text("scopes").orEmpty(),
            )
        }
    }
}

/** The client ID ChatGPT issued to this app, and the ChatGPT account it belongs to once an ID token proved it. */
private class Registration(val clientId: String, val subject: String?) {
    fun toJson() = buildJsonObject { put("client_id", clientId); put("sub", subject) }.toString()

    companion object {
        fun fromJson(json: JsonObject): Registration? = json.text("client_id")?.let { Registration(it, json.text("sub")) }
    }
}

/**
 * The one keeper of a ChatGPT connection: sign-in, saved tokens, refresh and disconnect. Everything runs in [scope],
 * which lives as long as the app process, so a sign-in goes on while the browser covers the app.
 *
 * [store] belongs to one owner of records; [device] holds the one name of this installation that OpenAI asks for.
 * [openPage] gets the sign-in address, which holds one-time values: open it, do not log it. [browserReturned] runs when
 * the browser has delivered its result, so the app can come to the front.
 */
internal class SignIn(
    private val store: SecretStore,
    private val device: SecretStore,
    private val http: OkHttpClient,
    private val endpoints: Endpoints,
    private val scope: CoroutineScope,
    private val returnLink: String,
    private val openPage: suspend (String) -> Unit,
    private val browserReturned: suspend () -> Unit = {},
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val signInMillis: Long = SIGN_IN_MILLIS,
) {
    private val state = MutableStateFlow<Connection>(Connection.Loading)
    val connection: StateFlow<Connection> = state

    private val stepList = MutableStateFlow<List<StepResult>>(emptyList())
    val steps: StateFlow<List<StepResult>> = stepList

    /** Guards the saved session: a rotated refresh token must never be used twice. */
    private val sessionLock = Mutex()
    private var signIn: Job? = null

    private val loading = scope.launch {
        state.value = try {
            stepList.value = read(STEPS)?.let(::stepsFromJson).orEmpty()
            // A sign-in that was running when the process died: its listener and one-time values are gone.
            val lost = read(PENDING) != null
            if (lost) {
                delete(PENDING)
                note(Step.CALLBACK, "app_was_closed")
            }
            saved(if (lost) Failure(Problem.SIGN_IN_LOST, "app_was_closed") else null)
        } catch (e: Failure) {
            saved(e)
        }
    }

    fun start(askAgain: Boolean, otherAccount: Boolean) {
        val before = state.value
        if (before == Connection.SigningIn || before == Connection.Loading || !state.compareAndSet(before, Connection.SigningIn)) return
        signIn = scope.launch {
            state.value = try {
                signIn(askAgain, otherAccount)
            } catch (e: Failure) {
                saved(e)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { state.value = saved(Failure(Problem.SIGN_IN_CANCELLED, "cancelled")) }
                throw e
            }
        }
    }

    fun cancel() {
        signIn?.cancel()
    }

    fun welcomeSeen() {
        (state.value as? Connection.Connected)?.let { state.value = it.copy(firstTime = false) }
    }

    /** A token for one request. [refused] is a token the server just answered 401 to; it is replaced even if it looks fresh. */
    suspend fun accessToken(refused: String? = null): String = sessionLock.withLock {
        val session = session() ?: throw Failure(Problem.REVOKED, "not_connected")
        if (!session.planAllowed) throw Failure(Problem.NO_PLAN_PERMISSION, "plan_scope_missing")
        val fresh = session.expiresAt - nowSeconds() > REFRESH_BEFORE_SECONDS
        if (fresh && session.accessToken != refused) return@withLock session.accessToken
        // Once the refresh token is spent, its replacement must reach the store even if the user leaves the screen.
        withContext(NonCancellable) { refresh(session) }.accessToken
    }

    /** How [step] went, for the report. A storage that cannot keep it must not end the sign-in. */
    suspend fun note(step: Step, error: String?) {
        stepList.value = (stepList.value.filter { it.step != step } + StepResult(step, error)).sortedBy { it.step }
        try {
            write(STEPS, stepList.value.toJson())
        } catch (e: Failure) {
            // It is still in memory; what matters is stored on its own and fails on its own.
        }
    }

    /** Deletes the tokens on the device first, so that they are gone even without a network, then tells OpenAI. */
    suspend fun disconnect(): Unit = withContext(NonCancellable) {
        val old = deleteSession()
        val gone = Connection.NotConnected(registered = registration() != null)
        settle(gone)
        // OpenAI can take long to answer, and the user may have started a new sign-in by then.
        state.compareAndSet(gone, gone.copy(disconnected = if (revoke(old)) Disconnected.CONFIRMED else Disconnected.NOT_CONFIRMED))
    }

    /** The server answered [failure] to a request with [token], although it was fresh: the connection is not what it seems. */
    suspend fun refused(token: String, failure: Failure): Unit = sessionLock.withLock {
        val session = session()?.takeIf { it.accessToken == token } ?: return@withLock
        when (failure.problem) {
            Problem.REVOKED -> delete(SESSION)
            Problem.NO_PLAN_PERMISSION -> write(SESSION, session.withoutPlan().toJson())
            else -> return@withLock
        }
        settle(saved(failure))
    }

    /** Shows [now], unless a sign-in is running: that one shows its own end. */
    private fun settle(now: Connection) = state.update { if (it == Connection.SigningIn) it else now }

    /** The owner leaves this device: nothing of the connection stays. */
    suspend fun forget(): Unit = withContext(NonCancellable) {
        loading.join()
        signIn?.cancel()
        signIn?.join()
        val old = deleteSession()
        listOf(REGISTRATION, PENDING, STEPS).forEach { store.delete(it) }
        stepList.value = emptyList()
        state.value = Connection.NotConnected(registered = false)
        revoke(old)
    }

    /** The deleted session. One that cannot be read any more is deleted all the same. */
    private suspend fun deleteSession(): Session? = sessionLock.withLock {
        val old = try {
            session()
        } catch (e: Failure) {
            null
        }
        store.delete(SESSION)
        old
    }

    private suspend fun signIn(askAgain: Boolean, otherAccount: Boolean): Connection {
        stepList.value = emptyList()
        write(PENDING, "1")
        val known = if (otherAccount) null else registration()
        val state = randomText()
        val nonce = randomText()
        val verifier = randomText()
        try {
            step(Step.LISTENER) { CallbackListener.open(returnLink) }.use { listener ->
                val page = authorizeUrl(listener.redirectUri, state, nonce, verifier, known?.clientId, askAgain)
                step(Step.BROWSER) {
                    withTimeoutOrNull(signInMillis) { openPage(page) } ?: throw Failure(Problem.SIGN_IN_TIMEOUT, "browser_timeout")
                }
                val callback = step(Step.CALLBACK) { listener.await(signInMillis) }
                browserReturned()
                step(Step.STATE) {
                    if (!sameSecret(callback["state"].orEmpty(), state)) throw Failure(Problem.SIGN_IN_UNSAFE, "state")
                    if (callback["iss"] != null && callback["iss"] != Endpoints.ISSUER) {
                        throw Failure(Problem.SIGN_IN_UNSAFE, "callback_issuer")
                    }
                }
                val issued = callback["client_id"]?.takeIf { CLIENT_ID.matches(it) && it != NEW_REGISTRATION }
                callback["error"]?.let { error ->
                    note(Step.PLAN, plainCode(error))
                    if (known == null && issued != null) keepForRetry(issued)
                    val problem = if (error == "access_denied") Problem.PLAN_DECLINED else Problem.SIGN_IN_REFUSED
                    throw Failure(problem, error, callback["error_description"])
                }
                val clientId = step(Step.REGISTRATION) {
                    when {
                        known == null -> issued ?: throw Failure(Problem.SIGN_IN_UNSAFE, "client_id_missing")
                        callback["client_id"] == null || issued == known.clientId -> known.clientId
                        else -> throw Failure(Problem.SIGN_IN_UNSAFE, "client_id_changed")
                    }
                }
                if (known == null) keepForRetry(clientId)
                val tokens = step(Step.TOKEN) {
                    val code = callback["code"]?.ifEmpty { null } ?: throw Failure(Problem.SIGN_IN_UNSAFE, "code_missing")
                    exchange(code, clientId, verifier, listener.redirectUri)
                }
                val identity = step(Step.ID_TOKEN) {
                    val idToken = tokens.text("id_token") ?: throw Failure(Problem.SIGN_IN_UNSAFE, "id_token_missing")
                    val who = verifyIdToken(idToken, signingKeys(), clientId, nonce, nowSeconds())
                    if (known?.subject != null && known.subject != who.subject) throw Failure(Problem.OTHER_ACCOUNT, "subject_changed")
                    who
                }
                return withContext(NonCancellable) { connect(sessionOf(tokens, clientId, identity.email, old = null), identity.subject, known) }
            }
        } finally {
            withContext(NonCancellable) { store.delete(PENDING) }
        }
    }

    private suspend fun connect(session: Session, subject: String, known: Registration?): Connection {
        val replaced = sessionLock.withLock {
            val old = session()
            if (old?.planAllowed == true && !session.planAllowed) {
                // The connection that works stays; the new one would be of no use.
                scope.launch { revoke(session) }
                note(Step.PLAN, "plan_scope_missing")
                throw Failure(Problem.PLAN_DECLINED, "plan_scope_missing")
            }
            write(SESSION, session.toJson())
            old
        }
        write(REGISTRATION, Registration(session.clientId, subject).toJson())
        note(Step.PLAN, if (session.planAllowed) null else "plan_scope_missing")
        // Another ChatGPT account took the place of the last one, whose session would otherwise stay open at OpenAI.
        if (replaced != null && replaced.clientId != session.clientId) scope.launch { revoke(replaced) }
        return if (session.planAllowed) {
            Connection.Connected(session.email, firstTime = known?.subject == null)
        } else {
            Connection.PlanDeclined(session.email)
        }
    }

    /** A sign-in that fails after ChatGPT registered the app goes on with that client ID next time, unless one works already. */
    private suspend fun keepForRetry(clientId: String) {
        if (session() == null) write(REGISTRATION, Registration(clientId, null).toJson())
    }

    private suspend fun authorizeUrl(
        redirectUri: String,
        state: String,
        nonce: String,
        verifier: String,
        clientId: String?,
        askAgain: Boolean,
    ): String {
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        return endpoints.authorize.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", clientId ?: NEW_REGISTRATION)
            .apply { if (clientId == null) addQueryParameter("agent_name_hint", AGENT_NAME) }
            .apply { if (clientId != null && askAgain) addQueryParameter("prompt", "consent") }
            .addQueryParameter("ext_agent_host_id", hostId())
            .addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("scope", SCOPES)
            .addQueryParameter("resource", Endpoints.RESOURCE)
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("code_challenge", base64(challenge))
            .build().toString()
    }

    /** One random name for this installation, made before the first sign-in and kept. */
    private suspend fun hostId(): String =
        stored { device.read(HOST) } ?: "urn:uuid:${UUID.randomUUID()}".also { name -> stored { device.write(HOST, name) } }

    private suspend fun exchange(code: String, clientId: String, verifier: String, redirectUri: String): JsonObject {
        val (status, body) = post(
            endpoints.token, "grant_type" to "authorization_code", "client_id" to clientId, "code" to code,
            "code_verifier" to verifier, "redirect_uri" to redirectUri, "resource" to Endpoints.RESOURCE,
        )
        if (status != 200) throw refusal(ServerError.of(status, body))
        return parseObject(body) ?: throw Failure(Problem.SIGN_IN_REFUSED, "token_answer_format")
    }

    private suspend fun refresh(session: Session): Session {
        val token = session.refreshToken ?: endSession("no_refresh_token")
        val (status, body) = try {
            post(
                endpoints.token, "grant_type" to "refresh_token", "client_id" to session.clientId,
                "refresh_token" to token, "resource" to Endpoints.RESOURCE,
            )
        } catch (e: Failure) {
            note(Step.REFRESH, e.code)
            throw e
        }
        if (status != 200) {
            val error = ServerError.of(status, body)
            note(Step.REFRESH, plainCode(error.label))
            if (error.code in DEAD_REFRESH) endSession(error.label)
            throw refusal(error)
        }
        val answer = parseObject(body) ?: throw Failure(Problem.BUSY, "refresh_answer_format")
        return sessionOf(answer, session.clientId, session.email, old = session).also {
            write(SESSION, it.toJson())
            note(Step.REFRESH, null)
        }
    }

    private suspend fun endSession(code: String): Nothing {
        delete(SESSION)
        val ended = Failure(Problem.REVOKED, code)
        settle(saved(ended))
        throw ended
    }

    /** Access token, refresh token, expiry and scopes always change together, as one stored value. */
    private fun sessionOf(tokens: JsonObject, clientId: String, email: String?, old: Session?) = Session(
        clientId = clientId,
        email = email,
        accessToken = tokens.text("access_token") ?: throw Failure(Problem.SIGN_IN_REFUSED, "access_token_missing"),
        refreshToken = tokens.text("refresh_token") ?: old?.refreshToken,
        expiresAt = nowSeconds() + (tokens.long("expires_in") ?: 0),
        scopes = tokens.text("scope") ?: old?.scopes.orEmpty(),
    )

    private suspend fun signingKeys(): JsonObject {
        val (status, body) = http.exchange(Request.Builder().url(endpoints.jwks).build()) { it.code to it.body.string() }
        return parseObject(body).takeIf { status == 200 } ?: throw Failure(Problem.BUSY, "jwks_http_$status")
    }

    private suspend fun revoke(session: Session?): Boolean {
        val refreshToken = session?.refreshToken ?: return false
        repeat(2) {
            try {
                val (status, _) = post(
                    endpoints.revoke, "token" to refreshToken, "token_type_hint" to "refresh_token", "client_id" to session.clientId,
                )
                if (status == 200) return true
                if (status < 500) return false
            } catch (e: Failure) {
                // No network: the second try, then "not confirmed".
            }
        }
        return false
    }

    private suspend fun post(url: String, vararg fields: Pair<String, String>): Pair<Int, String> {
        val form = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        return http.exchange(Request.Builder().url(url).post(form).build()) { it.code to it.body.string() }
    }

    private fun refusal(error: ServerError) =
        error.failure(if (error.status >= 500 || error.status == 429) Problem.BUSY else Problem.SIGN_IN_REFUSED)

    private suspend fun <T> step(step: Step, work: suspend () -> T): T {
        val result = try {
            work()
        } catch (e: Failure) {
            note(step, e.code)
            throw e
        }
        note(step, null)
        return result
    }

    private suspend fun session() = read(SESSION)?.let(::parseObject)?.let(Session::fromJson)

    private suspend fun registration() = read(REGISTRATION)?.let(::parseObject)?.let(Registration::fromJson)

    private suspend fun read(name: String): String? = stored { store.read(name) }

    private suspend fun write(name: String, value: String) = stored { store.write(name, value) }

    private suspend fun delete(name: String) = stored { store.delete(name) }

    /** A full or broken storage ends the sign-in or request with words instead of a crash. */
    private suspend fun <T> stored(work: suspend () -> T): T = try {
        work()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw Failure(Problem.NOT_STORED, e.javaClass.simpleName)
    }

    /** What the store says, with the reason for the last failure. */
    private suspend fun saved(problem: Failure? = null): Connection = try {
        val session = session()
        when {
            session?.planAllowed == true -> Connection.Connected(session.email, firstTime = false, problem)
            session != null || problem?.problem == Problem.PLAN_DECLINED -> Connection.PlanDeclined(session?.email, problem)
            else -> Connection.NotConnected(registration() != null, problem)
        }
    } catch (e: Failure) {
        Connection.NotConnected(registered = false, problem ?: e)
    }
}

private fun randomText() = base64(ByteArray(32).also(SecureRandom()::nextBytes))

private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun List<StepResult>.toJson(): String = buildJsonArray {
    this@toJson.forEach { add(buildJsonObject { put("step", it.step.name); put("error", it.error) }) }
}.toString()

private fun stepsFromJson(text: String): List<StepResult> = (Json.parseToJsonElement(text) as JsonArray).mapNotNull { entry ->
    val step = Step.entries.find { it.name == (entry as JsonObject).text("step") } ?: return@mapNotNull null
    StepResult(step, (entry as JsonObject).text("error"))
}
