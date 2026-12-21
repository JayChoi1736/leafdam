package app.leafdam.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.postgrest
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** How long one photo upload or download may take before it counts as no answer. */
private const val PHOTO_TRANSFER_MILLIS = 120_000L

/**
 * rpc/sync_write and rpc/read_own_rows on the account server, with the client's own session
 * (docs/supabase-local.md "버전 비교 쓰기", "클라이언트 API와 거부 응답"). The server checks that
 * `row_data.user_id` is the session's user (AC-05), so even a session that changed between the
 * check and the request cannot write another account's row; it reads only the session's own rows.
 * When the server refuses the session itself (HTTP 401: it ended on another device or its account
 * was deleted, docs/withdrawal.md), [onSessionRefused] runs before the refusal is returned.
 *
 * Photo files go to the private growth-photos bucket through the Storage API with the same
 * session (docs/photo-storage.md). Storage answers most refusals with HTTP 400 and the real status
 * in the body's `statusCode`, which is what is read here.
 */
class SupabaseSyncServer(
    private val supabase: SupabaseClient,
    private val onSessionRefused: suspend () -> Unit = {},
) : SyncServer {
    private val storage = "${supabase.supabaseHttpUrl}/storage/v1"

    override fun sessionUserId(): String? = supabase.auth.currentSessionOrNull()?.user?.id

    override suspend fun write(requestId: String, request: JsonObject): WriteOutcome = try {
        val parameters = buildJsonObject {
            put("request_id", requestId)
            request.forEach { (key, value) -> put(key, value) }
        }
        writeOutcomeOf(supabase.postgrest.rpc("sync_write", parameters).data)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RestException) {
        if (e.statusCode == 401) onSessionRefused()
        WriteOutcome.Refused(e.statusCode)
    } catch (e: Exception) {
        WriteOutcome.Unreachable // no answer (HttpRequestException, timeout) or an answer that could not be read
    }

    override suspend fun readOwnRows(): JsonObject? = try {
        Json.parseToJsonElement(supabase.postgrest.rpc("read_own_rows", JsonObject(emptyMap())).data).jsonObject
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e is RestException && e.statusCode == 401) onSessionRefused()
        null // refused, no answer, or an answer that could not be read: the next pull reads again
    }

    override suspend fun uploadPhoto(path: String, bytes: ByteArray, mimeType: String?): PhotoUpload = attempt(PhotoUpload.Failed) {
        val token = supabase.auth.currentAccessTokenOrNull() ?: return@attempt PhotoUpload.Failed
        val response = supabase.httpClient.post("$storage/object/$PHOTO_BUCKET/$path") {
            bearerAuth(token)
            header("x-upsert", "false") // never overwrite: an object already there is this photo from an earlier try
            header(HttpHeaders.CacheControl, PHOTO_CACHE_CONTROL)
            contentType(mimeType?.let { runCatching { ContentType.parse(it) }.getOrNull() } ?: ContentType.Application.OctetStream)
            setBody(bytes)
            timeout { requestTimeoutMillis = PHOTO_TRANSFER_MILLIS }
        }
        when (storageStatus(response)) {
            in 200..299, 409 -> PhotoUpload.Stored
            413 -> PhotoUpload.Refused(PhotoRefusal.TOO_LARGE)
            415 -> PhotoUpload.Refused(PhotoRefusal.NOT_AN_IMAGE)
            else -> PhotoUpload.Failed // session, server or rate limits: these pass
        }
    }

    override suspend fun deletePhoto(path: String): Boolean = attempt(false) {
        val token = supabase.auth.currentAccessTokenOrNull() ?: return@attempt false
        val response = supabase.httpClient.delete("$storage/object/$PHOTO_BUCKET/$path") { bearerAuth(token) }
        // A missing key is refused like another account's (docs/supabase-local.md), so ask the bucket: nothing to sign is gone.
        response.status.isSuccess() || sign(path) is Link.Missing
    }

    override suspend fun downloadPhoto(path: String): ByteArray? = attempt(null) {
        val link = sign(path) as? Link.Signed ?: return@attempt null
        // The link is the permission: no session goes with it.
        val response = supabase.httpClient.get(link.url) { timeout { requestTimeoutMillis = PHOTO_TRANSFER_MILLIS } }
        if (response.status.isSuccess()) response.readRawBytes() else null
    }

    /**
     * A link to the photo at [path] that works without a session for [PHOTO_LINK_SECONDS], or null
     * when the session may not have one. The app uses it at once and never keeps it.
     */
    suspend fun photoLink(path: String): String? = attempt(null) { (sign(path) as? Link.Signed)?.url }

    private sealed interface Link {
        data class Signed(val url: String) : Link

        /** The bucket has nothing at the path the session may see. */
        data object Missing : Link

        data object Failed : Link
    }

    private suspend fun sign(path: String): Link {
        val token = supabase.auth.currentAccessTokenOrNull() ?: return Link.Failed
        val response = supabase.httpClient.post("$storage/object/sign/$PHOTO_BUCKET/$path") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("expiresIn", PHOTO_LINK_SECONDS) }.toString())
        }
        val status = storageStatus(response)
        if (status == 404) return Link.Missing
        if (status !in 200..299) return Link.Failed
        val signed = Json.parseToJsonElement(response.bodyAsText()).jsonObject["signedURL"]?.jsonPrimitive?.content ?: return Link.Failed
        return Link.Signed(storage + signed)
    }

    /** Storage's status: the body's `statusCode` for its HTTP 400 answers, else the HTTP status. */
    private suspend fun storageStatus(response: HttpResponse): Int {
        if (response.status.value != 400) return response.status.value
        return try {
            Json.parseToJsonElement(response.bodyAsText()).jsonObject["statusCode"]?.jsonPrimitive?.content?.toIntOrNull() ?: 400
        } catch (e: Exception) {
            400
        }
    }

    private inline fun <T> attempt(noAnswer: T, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        noAnswer // offline, timed out, or an answer that could not be read
    }
}
