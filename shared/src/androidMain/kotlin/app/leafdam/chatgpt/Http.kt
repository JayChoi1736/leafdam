package app.leafdam.chatgpt

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The one client for OpenAI. [userAgent] says only the app's name: Android's default header names the phone model. */
internal fun openAiClient(userAgent: String): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    // The model can think for a while before the first word arrives.
    .readTimeout(180, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    // A question must not be sent (and paid) twice, and no token may follow a redirect to another address.
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .addInterceptor { it.proceed(it.request().newBuilder().header("User-Agent", userAgent).build()) }
    .build()

/**
 * Sends [request] and hands the answer to [read], which may block. Cancelling the coroutine cancels the call, which also
 * wakes a blocked read. When the server could not be reached it is [Problem.NO_NETWORK]. When the connection broke later,
 * the server may have worked on the request already: that is [answerLost].
 */
internal suspend fun <T> OkHttpClient.exchange(
    request: Request,
    answerLost: Problem = Problem.NO_NETWORK,
    read: (Response) -> T,
): T = coroutineScope {
    val call = newCall(request)
    val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { call.execute().use(read) }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive() // the user stopped it: not a failure to report
        if (e !is IOException) throw e
        val notReached = e is UnknownHostException || e is ConnectException || e is NoRouteToHostException || e is SSLHandshakeException
        throw Failure(if (notReached) Problem.NO_NETWORK else answerLost, e.javaClass.simpleName)
    } finally {
        canceller.cancel()
    }
}

/**
 * What a refusal says: `{"error":{"code","param","message"}}`, `{"error":"code","error_description"}` or only
 * `{"detail"}`. [code] and [param] decide what happens; [words] only explain.
 */
internal class ServerError(val status: Int, val code: String?, val param: String?, val words: String?) {
    /** For the screen and the report. */
    val label = listOfNotNull("http_$status", code, param).joinToString(".")

    fun failure(problem: Problem) = Failure(problem, label, words)

    companion object {
        fun of(status: Int, body: String): ServerError {
            val root = parseObject(body)
            return of(status, root?.get("error"), root?.text("detail") ?: root?.text("error_description"))
        }

        fun of(status: Int, error: JsonElement?, words: String? = null): ServerError = when (error) {
            is JsonObject -> ServerError(status, error.text("code") ?: error.text("type"), error.text("param"), error.text("message") ?: words)
            is JsonPrimitive -> ServerError(status, error.content.takeIf { error.isString }, null, words)
            else -> ServerError(status, null, null, words)
        }
    }
}
