package app.leafdam.fake

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What the server does wrong. One at a time; [NORMAL] does nothing wrong. */
enum class Mode {
    NORMAL,

    // Sign-in
    DECLINE, WRONG_STATE, WRONG_NONCE, BAD_SIGNATURE, WRONG_AUDIENCE, WRONG_ISSUER, EXPIRED_ID_TOKEN, NO_PLAN_SCOPE, OTHER_ACCOUNT, SLOW_REVOKE,

    // Requests
    REVOKED, USAGE_LIMIT, USAGE_LIMIT_MID_STREAM, FAILED_MID_STREAM, CUT_STREAM, INCOMPLETE, NOT_ELIGIBLE, NO_SCHEMA, NO_IMAGES,
    DETAIL_ONLY, SLOW, REFUSE_TOKENS, PLAN_WITHDRAWN, NO_ANSWER,

    // Complete answers that must not be shown as they are
    FREE_TEXT, CERTAIN_WORDS,
}

/** One request as it arrived. */
class Recorded(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: ByteArray) {
    val form: Map<String, String> get() = parseQuery(String(body))
    val json: JsonObject get() = Json.parseToJsonElement(String(body)).jsonObject

    private val content: List<JsonObject>
        get() = (json.getValue("input") as JsonArray).flatMap { (it.jsonObject.getValue("content") as JsonArray).map { part -> part.jsonObject } }

    /** The text parts of a question, as sent. */
    val texts: List<String> get() = content.filter { it.text("type") == "input_text" }.map { it.text("text")!! }

    /** The photos of a question, decoded. */
    val images: List<ByteArray>
        get() = content.filter { it.text("type") == "input_image" }
            .map { Base64.getDecoder().decode(it.text("image_url")!!.removePrefix("data:image/jpeg;base64,")) }
}

private class Grant(val clientId: String, val redirectUri: String, val challenge: String, val nonce: String, val subject: String)

private class Tokens(val clientId: String, val subject: String, var access: String, var refresh: String, var accessUntil: Long)

/**
 * OpenAI's sign-in and the few API addresses Leafdam uses, on [host] only. It is strict where the documents are: PKCE,
 * one-time codes, the same redirect address twice, rotated refresh tokens, `store:false`, `stream:true` and the fields
 * this route refuses. Everything that arrives is kept in [requests].
 *
 * With [askInBrowser] the authorization address answers with a page that has "allow" and "decline"; otherwise it
 * redirects at once.
 */
class FakeOpenAi(host: String = "127.0.0.1", port: Int = 0, private val askInBrowser: Boolean = false) : Closeable {
    private val socket = ServerSocket(port, 50, InetAddress.getByName(host))
    val url = "http://127.0.0.1:${socket.localPort}"

    @Volatile
    var mode = Mode.NORMAL

    /** How long an access token lives. Under two minutes, the app refreshes before every request. */
    @Volatile
    var accessSeconds = 3600L

    /** Called for each request; the program prints them. */
    @Volatile
    var onRequest: (Recorded) -> Unit = {}

    val requests = CopyOnWriteArrayList<Recorded>()

    /** Every secret this server ever saw or gave out: none of them may show up in a log, file or report. */
    val secrets: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val otherKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val grants = ConcurrentHashMap<String, Grant>()
    private val sessions = CopyOnWriteArrayList<Tokens>()

    init {
        thread(name = "fake-openai", isDaemon = true) {
            while (!socket.isClosed) {
                val connection = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                thread(name = "fake-openai-request", isDaemon = true) { serve(connection) }
            }
        }
    }

    fun to(path: String) = requests.filter { it.path == path }

    /** Questions that arrived, oldest first. */
    val questions: List<Recorded> get() = to(RESPONSES)

    override fun close() = socket.close()

    /** From now on every access token given out so far is refused; the refresh tokens still work. */
    fun endAccessTokens() = sessions.forEach { it.accessUntil = 0 }

    private fun serve(connection: Socket) {
        connection.use {
            try {
                val request = read(connection.getInputStream()) ?: return
                if (!request.path.startsWith("/fake/")) {
                    requests += request
                    onRequest(request)
                }
                val answer = answer(request)
                val out = connection.getOutputStream()
                out.write("HTTP/1.1 ${answer.status} Fake\r\n".toByteArray())
                val headers = answer.headers + ("Connection" to "close") +
                    if (answer.stream == null) mapOf("Content-Length" to answer.body.size.toString()) else emptyMap()
                out.write(headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }.toByteArray())
                out.write("\r\n".toByteArray())
                out.write(answer.body)
                out.flush()
                answer.stream?.invoke { event ->
                    out.write("event: ${event.text("type")}\ndata: $event\n\n".toByteArray())
                    out.flush()
                }
            } catch (e: IOException) {
                // The app went away.
            }
        }
    }

    private class Answer(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(),
        /** Sends events; the connection closes when it returns. */
        val stream: (((JsonObject) -> Unit) -> Unit)? = null,
    )

    private fun json(status: Int, body: JsonObject) = Answer(status, body.toString().toByteArray(), mapOf("Content-Type" to "application/json"))

    private fun apiError(status: Int, code: String, param: String? = null) =
        json(status, buildJsonObject { put("error", errorObject(code, param)) })

    private fun errorObject(code: String, param: String?) = buildJsonObject {
        put("message", "The fake server refuses with $code.")
        put("type", "invalid_request_error")
        put("code", code)
        put("param", param)
    }

    private fun answer(request: Recorded): Answer = when (request.path) {
        "/fake/mode" -> {
            request.query["set"]?.let { mode = Mode.valueOf(it) }
            request.query["access_seconds"]?.let { accessSeconds = it.toLong() }
            json(200, buildJsonObject { put("mode", mode.name); put("access_seconds", accessSeconds) })
        }
        "/fake/decide" -> decide(request.query)
        "/api/accounts/authorize" -> authorize(request.query)
        "/api/accounts/oauth/token" -> token(request.form)
        "/api/accounts/oauth/revoke" -> {
            if (mode == Mode.SLOW_REVOKE) Thread.sleep(3_000)
            sessions.removeAll { it.refresh == request.form["token"] }
            Answer(200)
        }
        "/.well-known/jwks.json" -> json(200, jwks())
        "/v1/models" -> authorized(request) { json(200, models()) }
        RESPONSES -> authorized(request) { respond(request) }
        else -> Answer(404)
    }

    // Sign-in

    private fun authorize(query: Map<String, String>): Answer {
        val known = query["client_id"]
        val wrong = when {
            known != "dynamic_agent_client" && known?.startsWith("oaiapp_") != true -> "client_id"
            known == "dynamic_agent_client" && query["agent_name_hint"].isNullOrBlank() -> "agent_name_hint"
            known != "dynamic_agent_client" && "agent_name_hint" in query -> "agent_name_hint"
            !Regex("urn:uuid:[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(query["ext_agent_host_id"].orEmpty()) -> "ext_agent_host_id"
            query["response_type"] != "code" -> "response_type"
            !Regex("http://127\\.0\\.0\\.1:\\d+/auth/callback").matches(query["redirect_uri"].orEmpty()) -> "redirect_uri"
            query["scope"]?.split(' ')?.toSet() != SCOPES -> "scope"
            query["resource"] != RESOURCE -> "resource"
            query["code_challenge_method"] != "S256" -> "code_challenge_method"
            listOf("state", "nonce", "code_challenge").any { (query[it]?.length ?: 0) < 43 } -> "state, nonce or code_challenge"
            else -> null
        }
        if (wrong != null) return page("invalid_request: $wrong", 400)
        secrets += listOf(query.getValue("state"), query.getValue("nonce"))
        if (!askInBrowser) return decide(query + ("allow" to if (mode == Mode.DECLINE) "0" else "1"))
        fun link(allow: String) = "/fake/decide?allow=$allow&" + query.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        return page(
            """<h1>Fake OpenAI</h1><p>${query["agent_name_hint"] ?: "the app"} wants to use your ChatGPT plan.</p>
            <p><a href="${link("1")}">Allow</a></p><p><a href="${link("0")}">Decline</a></p>""",
        )
    }

    private fun decide(query: Map<String, String>): Answer {
        val clientId = query.getValue("client_id").takeIf { it != "dynamic_agent_client" } ?: "oaiapp_${random(12)}"
        val result = linkedMapOf<String, String>()
        if (query["allow"] == "1") {
            val code = "code_${random(32)}".also { secrets += it }
            grants[code] = Grant(
                clientId, query.getValue("redirect_uri"), query.getValue("code_challenge"), query.getValue("nonce"),
                if (mode == Mode.OTHER_ACCOUNT) "user-other" else "user-fake",
            )
            result["code"] = code
            result["scope"] = query.getValue("scope")
        } else {
            result["error"] = "access_denied"
        }
        result["state"] = if (mode == Mode.WRONG_STATE) random(32) else query.getValue("state")
        result["client_id"] = clientId
        val target = query.getValue("redirect_uri") + "?" + result.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        return Answer(302, headers = mapOf("Location" to target))
    }

    private fun token(form: Map<String, String>): Answer {
        fun refuse(code: String) = json(400, buildJsonObject { put("error", code); put("error_description", "The fake server refuses with $code.") })
        if (form["resource"] != RESOURCE) return refuse("invalid_target")
        when (form["grant_type"]) {
            "authorization_code" -> {
                val grant = grants.remove(form["code"]) ?: return refuse("invalid_grant")
                val verifier = form["code_verifier"].orEmpty().also { secrets += it }
                val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
                if (grant.clientId != form["client_id"] || grant.redirectUri != form["redirect_uri"] || grant.challenge != challenge) {
                    return refuse("invalid_grant")
                }
                val session = Tokens(grant.clientId, grant.subject, newToken("access"), newToken("refresh"), until())
                sessions += session
                return json(200, tokenAnswer(session, idToken(grant)))
            }
            "refresh_token" -> {
                val session = sessions.find { it.refresh == form["refresh_token"] && it.clientId == form["client_id"] }
                if (mode == Mode.REVOKED || session == null) return refuse("invalid_grant")
                session.access = newToken("access")
                session.refresh = newToken("refresh")
                session.accessUntil = until()
                return json(200, tokenAnswer(session, idToken = null))
            }
            else -> return refuse("unsupported_grant_type")
        }
    }

    private fun until() = System.currentTimeMillis() / 1000 + accessSeconds

    private fun newToken(kind: String) = "fake_${kind}_${random(48)}".also { secrets += it }

    private fun tokenAnswer(session: Tokens, idToken: String?) = buildJsonObject {
        put("access_token", session.access)
        put("refresh_token", session.refresh)
        if (idToken != null) put("id_token", idToken)
        put("token_type", "Bearer")
        put("expires_in", accessSeconds)
        put("scope", (if (mode == Mode.NO_PLAN_SCOPE) SCOPES - PLAN_SCOPE else SCOPES).joinToString(" "))
    }

    private fun idToken(grant: Grant): String {
        val now = System.currentTimeMillis() / 1000
        val header = buildJsonObject { put("alg", "RS256"); put("typ", "JWT"); put("kid", KEY_ID) }
        val claims = buildJsonObject {
            put("iss", if (mode == Mode.WRONG_ISSUER) "https://auth.example.com" else ISSUER)
            put("aud", if (mode == Mode.WRONG_AUDIENCE) "oaiapp_someone_else" else grant.clientId)
            put("sub", grant.subject)
            put("email", EMAIL)
            put("nonce", if (mode == Mode.WRONG_NONCE) random(32) else grant.nonce)
            put("iat", if (mode == Mode.EXPIRED_ID_TOKEN) now - 7200 else now)
            put("exp", if (mode == Mode.EXPIRED_ID_TOKEN) now - 3600 else now + 3600)
        }
        val signed = encoder.encodeToString(header.toString().toByteArray()) + "." + encoder.encodeToString(claims.toString().toByteArray())
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign((if (mode == Mode.BAD_SIGNATURE) otherKeys else keys).private)
            update(signed.toByteArray())
            sign()
        }
        return "$signed.${encoder.encodeToString(signature)}".also { secrets += it }
    }

    private fun jwks(): JsonObject {
        val public = keys.public as RSAPublicKey
        fun number(value: java.math.BigInteger) = encoder.encodeToString(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        val key = buildJsonObject {
            put("kty", "RSA"); put("use", "sig"); put("alg", "RS256"); put("kid", KEY_ID)
            put("n", number(public.modulus)); put("e", number(public.publicExponent))
        }
        return buildJsonObject { put("keys", JsonArray(listOf(key))) }
    }

    // API

    private fun authorized(request: Recorded, work: () -> Answer): Answer {
        val token = request.headers["authorization"]?.removePrefix("Bearer ")
        val live = sessions.any { it.access == token && it.accessUntil > System.currentTimeMillis() / 1000 }
        return when {
            mode == Mode.REVOKED || mode == Mode.REFUSE_TOKENS || !live -> apiError(401, "subscription_sharing_invalid_user")
            mode == Mode.PLAN_WITHDRAWN -> apiError(403, "chatpass_v2_scope_not_authorized")
            mode == Mode.NO_ANSWER -> throw IOException("closed without an answer")
            mode == Mode.DETAIL_ONLY -> json(403, buildJsonObject { put("detail", "Region not supported for $EMAIL") })
            else -> work()
        }
    }

    private fun models() = buildJsonObject {
        fun model(slug: String, name: String, visibility: String) = buildJsonObject {
            put("slug", slug); put("display_name", name); put("visibility", visibility)
        }
        put("models", JsonArray(listOf(model("fake-plant-1", "Fake Plant 1", "list"), model("fake-hidden", "Hidden", "hide"), model("fake-plant-mini", "Fake Plant Mini", "list"))))
    }

    private fun respond(request: Recorded): Answer {
        val body = request.json
        val refused = REFUSED_FIELDS.firstOrNull { it in body }
        val hasPhotos = request.images.isNotEmpty()
        return when {
            (body["store"] as? JsonPrimitive)?.booleanOrNull != false -> apiError(400, UNSUPPORTED, "store")
            (body["stream"] as? JsonPrimitive)?.booleanOrNull != true -> apiError(400, UNSUPPORTED, "stream")
            refused != null -> apiError(400, UNSUPPORTED, refused)
            mode == Mode.NOT_ELIGIBLE -> apiError(403, "subscription_sharing_user_not_eligible")
            mode == Mode.USAGE_LIMIT -> apiError(429, "subscription_sharing_usage_limit_exceeded")
            mode == Mode.NO_SCHEMA && "text" in body -> apiError(400, UNSUPPORTED, "text.format")
            mode == Mode.NO_IMAGES && hasPhotos -> apiError(400, UNSUPPORTED, "input[0].content[1].image_url")
            else -> Answer(200, headers = mapOf("Content-Type" to "text/event-stream"), stream = { send -> stream(request, send) })
        }
    }

    private fun stream(request: Recorded, send: (JsonObject) -> Unit) {
        fun event(type: String, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) =
            send(buildJsonObject { put("type", type); build() })

        fun failed(code: String) = event("response.failed") {
            put("response", buildJsonObject { put("status", "failed"); put("error", buildJsonObject { put("code", code); put("message", "Failed with $code.") }) })
        }
        event("response.created")
        if (mode == Mode.SLOW) Thread.sleep(SLOW_MILLIS)
        val pieces = sampleAnswer(request).chunked(40)
        pieces.forEachIndexed { index, piece ->
            if (index == pieces.size / 2) {
                when (mode) {
                    Mode.CUT_STREAM -> return
                    Mode.FAILED_MID_STREAM -> return failed("server_error")
                    Mode.USAGE_LIMIT_MID_STREAM -> return failed("subscription_sharing_usage_limit_exceeded")
                    Mode.INCOMPLETE -> return event("response.incomplete") {
                        put("response", buildJsonObject { put("incomplete_details", buildJsonObject { put("reason", "max_output_tokens") }) })
                    }
                    else -> Unit
                }
            }
            event("response.output_text.delta") { put("delta", piece) }
        }
        event("response.completed") {
            put("response", buildJsonObject {
                put("status", "completed")
                put("usage", buildJsonObject { put("input_tokens", 1234); put("output_tokens", 321); put("total_tokens", 1555) })
            })
        }
    }

    /** Different with and without records, so the comparison shows something. */
    private fun sampleAnswer(request: Recorded): String {
        if (mode == Mode.FREE_TEXT) return UNSAFE_WORDS
        if (mode == Mode.CERTAIN_WORDS) {
            return """{"verdict":"problem_suspected","summary":"아래 잎이 노랗게 보여요. $UNSAFE_WORDS","causes":[
                {"name":"과습","confidence":"high","evidence_from_photos":["$UNSAFE_WORDS"],"evidence_from_records":["$UNSAFE_WORDS"]},
                {"name":"뿌리가 썩었습니다","confidence":"high","evidence_from_photos":[],"evidence_from_records":[]}],
                "check_next":["흙이 젖어 있는지 만져 보세요."],"do_now":["살충제를 쓰세요.","물 1리터에 2ml를 타세요."],"missing":[]}"""
        }
        val withRecords = request.texts.any { "\"watering\"" in it }
        val photos = request.images.size
        val evidence = if (withRecords) """["최근 물주기 간격이 짧아 보여요."]""" else "[]"
        return """{"verdict":"problem_suspected","summary":"사진 ${photos}장을 봤어요. 아래쪽 잎이 노랗게 변한 것으로 보여요.","causes":[
            {"name":"과습","confidence":"${if (withRecords) "high" else "low"}","evidence_from_photos":["사진 1에서 아래 잎이 노래요."],"evidence_from_records":$evidence},
            {"name":"빛 부족","confidence":"low","evidence_from_photos":["사진 1에서 줄기가 길어 보여요."],"evidence_from_records":[]}],
            "check_next":["손가락 두 마디 깊이의 흙이 젖어 있는지 만져 보세요."],"do_now":["흙이 마를 때까지 물주기를 미뤄 보세요."],"missing":["잎 뒷면 사진"]}"""
    }

    private fun page(html: String, status: Int = 200) = Answer(
        status,
        """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width"><body style="font:20px sans-serif;margin:15vh 24px">$html</body>""".toByteArray(),
        mapOf("Content-Type" to "text/html; charset=utf-8"),
    )

    companion object {
        const val ISSUER = "https://auth.openai.com"
        const val RESOURCE = "https://api.openai.com/v1"
        const val RESPONSES = "/v1/responses"
        const val EMAIL = "owner@example.test"
        const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
        const val SLOW_MILLIS = 15_000L

        /** What [Mode.FREE_TEXT] answers and [Mode.CERTAIN_WORDS] puts into its fields. */
        const val UNSAFE_WORDS = "과습이 확실해요. 잎이 노래진 이유는 물을 너무 자주 준 데 있습니다. 흙이 과하게 젖어 뿌리가 썩었습니다."
        val SCOPES = setOf("openid", "profile", "email", "offline_access", "resource.invoke", PLAN_SCOPE)
        private const val KEY_ID = "fake-key"
        private const val UNSUPPORTED = "subscription_sharing_unsupported_capability"

        /** preview-limitations page, 2026-12-24. */
        private val REFUSED_FIELDS = listOf(
            "background", "conversation", "max_output_tokens", "max_tool_calls", "metadata", "moderation", "multi_agent", "prompt",
            "prompt_cache_retention", "safety_identifier", "temperature", "top_logprobs", "top_p", "truncation", "user", "previous_response_id",
        )
    }
}

private val encoder = Base64.getUrlEncoder().withoutPadding()

private fun random(bytes: Int) = encoder.encodeToString(ByteArray(bytes).also(SecureRandom()::nextBytes))

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

private fun parseQuery(query: String): Map<String, String> = query.split('&').filter { it.isNotEmpty() }
    .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }

private fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.content

private fun read(input: InputStream): Recorded? {
    val head = ByteArrayOutputStream()
    while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
        val byte = input.read()
        if (byte < 0) return null
        head.write(byte)
    }
    val lines = head.toString("ISO-8859-1").trim().split("\r\n")
    val (method, target) = lines.first().split(' ')
    val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
    val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
    var at = 0
    while (at < body.size) {
        val read = input.read(body, at, body.size - at)
        if (read < 0) return null
        at += read
    }
    return Recorded(method, target.substringBefore('?'), parseQuery(target.substringAfter('?', "")), headers, body)
}
