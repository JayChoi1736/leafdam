package app.leafdam.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.postgrest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * rpc/sync_write and rpc/read_own_rows on the account server, with the client's own session
 * (docs/supabase-local.md "버전 비교 쓰기", "클라이언트 API와 거부 응답"). The server checks that
 * `row_data.user_id` is the session's user (AC-05), so even a session that changed between the
 * check and the request cannot write another account's row; it reads only the session's own rows.
 */
class SupabaseSyncServer(private val supabase: SupabaseClient) : SyncServer {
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
        WriteOutcome.Refused(e.statusCode)
    } catch (e: Exception) {
        WriteOutcome.Unreachable // no answer (HttpRequestException, timeout) or an answer that could not be read
    }

    override suspend fun readOwnRows(): JsonObject? = try {
        Json.parseToJsonElement(supabase.postgrest.rpc("read_own_rows", JsonObject(emptyMap())).data).jsonObject
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null // refused, no answer, or an answer that could not be read: the next pull reads again
    }
}
