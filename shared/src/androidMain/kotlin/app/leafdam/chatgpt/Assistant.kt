package app.leafdam.chatgpt

import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Sends questions to the public Responses API with the user's own token (docs/chatgpt-symptom.md). */
internal class Assistant(private val http: OkHttpClient, private val endpoints: Endpoints, private val signIn: SignIn) {

    suspend fun models(): List<Model> = try {
        val models = authorized(Request.Builder().url(endpoints.models)) { response ->
            val body = response.body.string()
            if (response.code != 200) throw problemOf(ServerError.of(response.code, body))
            readModels(body)
        }
        if (models.isEmpty()) throw Failure(Problem.NO_MODEL, "empty_list")
        signIn.note(Step.MODELS, null)
        models
    } catch (e: Failure) {
        signIn.note(Step.MODELS, e.code)
        throw e
    }

    /** Returns only after `response.completed`. Anything else is a [Failure], with no partial answer. */
    suspend fun ask(question: Question): Reply {
        if (question.model.takesImages == false) throw Failure(Problem.NO_IMAGE_INPUT, "model_without_images")
        return try {
            stream(question, withSchema = true)
        } catch (e: SchemaRefused) {
            stream(question, withSchema = false)
        }
    }

    private class SchemaRefused : Exception()

    private class TokenRefused : Exception()

    private suspend fun stream(question: Question, withSchema: Boolean): Reply {
        val body = question.body(withSchema).toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(endpoints.responses).header("Accept", "text/event-stream").post(body)
        return authorized(request, answerLost = Problem.INTERRUPTED) { response ->
            if (response.code != 200) {
                val error = ServerError.of(response.code, response.body.string())
                if (withSchema && refusesSchema(error)) throw SchemaRefused()
                throw problemOf(error)
            }
            val (text, usage) = readStream(response)
            val answer = readAnswer(text) ?: throw Failure(Problem.UNREADABLE_ANSWER, if (withSchema) "answer_format" else "answer_format_schema_refused")
            Reply(answer, usage, withSchema)
        }
    }

    /** One 401 can mean an access token that ended early: refresh once and repeat. A second 401 is final. */
    private suspend fun <T> authorized(
        request: Request.Builder,
        answerLost: Problem = Problem.NO_NETWORK,
        read: (Response) -> T,
    ): T {
        var token = signIn.accessToken()
        try {
            return try {
                http.exchange(request.header("Authorization", "Bearer $token").build(), answerLost) {
                    if (it.code == 401) throw TokenRefused() else read(it)
                }
            } catch (e: TokenRefused) {
                token = signIn.accessToken(refused = token)
                http.exchange(request.header("Authorization", "Bearer $token").build(), answerLost, read)
            }
        } catch (e: Failure) {
            signIn.refused(token, e)
            throw e
        }
    }

    private fun readStream(response: Response): Pair<String, Usage?> {
        val text = StringBuilder()
        try {
            val source = response.body.source()
            while (true) {
                val line = source.readUtf8Line() ?: throw Failure(Problem.INTERRUPTED, "ended_without_completed")
                if (!line.startsWith("data:")) continue
                val event = parseObject(line.removePrefix("data:").trim()) ?: continue
                when (event.text("type")) {
                    "response.output_text.delta", "response.refusal.delta" -> text.append(event.text("delta").orEmpty())
                    "response.completed" -> return text.toString() to usageOf(event)
                    "response.failed" -> throw problemOf(ServerError.of(200, event.child("response")?.get("error")))
                    "response.incomplete" -> {
                        val reason = event.child("response")?.child("incomplete_details")?.text("reason")
                        throw Failure(Problem.INTERRUPTED, "incomplete_$reason")
                    }
                    "error" -> throw problemOf(ServerError.of(200, event["error"] ?: event))
                }
            }
        } catch (e: IOException) {
            throw Failure(Problem.INTERRUPTED, e.javaClass.simpleName)
        }
    }
}

private fun usageOf(completed: JsonObject): Usage? {
    val usage = completed.child("response")?.child("usage") ?: return null
    val input = usage.long("input_tokens") ?: return null
    val output = usage.long("output_tokens") ?: return null
    return Usage(input, output, usage.long("total_tokens") ?: (input + output))
}

/** The documented shape is `{"models":[{slug, display_name, visibility}]}`; the usual `{"data":[{id}]}` is read too. */
internal fun readModels(body: String): List<Model> {
    val root = parseObject(body) ?: return emptyList()
    val listed = root["models"] ?: root["data"]
    return (listed as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .filter { (it.text("visibility") ?: "list") == "list" }
        .mapNotNull { model ->
            val slug = model.text("slug") ?: model.text("id") ?: return@mapNotNull null
            val inputs = (model["input_modalities"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content }
            Model(slug, model.text("display_name") ?: slug, inputs?.contains("image"))
        }
}

/** A refusal that names the output format, or a 400 that names nothing: worth one try without the schema. */
private fun refusesSchema(error: ServerError): Boolean {
    if (error.status != 400) return false
    val where = error.param ?: return error.code == null || "schema" in error.code
    return where.startsWith("text") || "schema" in where
}

internal fun problemOf(error: ServerError): Failure {
    val code = error.code.orEmpty()
    val param = error.param.orEmpty()
    val problem = when {
        code == "subscription_sharing_user_not_eligible" -> Problem.PLAN_NOT_ELIGIBLE
        code == "chatpass_v2_scope_not_authorized" || code == "chatpass_v2_invalid_authorization_context" -> Problem.NO_PLAN_PERMISSION
        "usage_limit" in code || "rate_limit" in code || error.status == 429 -> Problem.USAGE_LIMIT
        code == "subscription_sharing_usage_unavailable" || code == "subscription_sharing_user_unavailable" ||
            "server_error" in code || "overloaded" in code || error.status >= 500 -> Problem.BUSY
        code == "subscription_sharing_invalid_user" || error.status == 401 -> Problem.REVOKED
        "image" in code || "image" in param -> Problem.NO_IMAGE_INPUT
        error.status == 403 -> Problem.BLOCKED
        error.status == 200 && code.isEmpty() -> Problem.INTERRUPTED
        else -> Problem.REJECTED
    }
    return error.failure(problem)
}
