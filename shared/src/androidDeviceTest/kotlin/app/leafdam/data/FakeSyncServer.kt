package app.leafdam.data

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * rpc/sync_write in memory, with the rules of the server's sync_write migration: a write applies
 * only on the row's current version (null for a new row), every applied write raises the version,
 * every answer is kept under its request_id and returned again for the same request, the same id
 * with another request is refused (400), another owner is refused (403), and a row under a plant
 * the server does not have is refused (409, 23503).
 */
class FakeSyncServer(var session: String?) : SyncServer {
    /** False: every request fails without reaching the server (airplane mode). */
    @Volatile
    var reachable = true

    /** The next request reaches the server and is written, but its answer is lost on the way back (SYNC-03a). */
    @Volatile
    var loseNextAnswer = false

    /** The server answers every request with this HTTP error and writes nothing. */
    @Volatile
    var failWith: Int? = null

    /** Every request that reached the server, in order: (request_id, request). */
    val received = mutableListOf<Pair<String, JsonObject>>()

    /** The server's rows by (table, id), with their server_version. */
    val rows = mutableMapOf<Pair<String, String>, JsonObject>()

    private val answers = mutableMapOf<String, Pair<JsonObject, String>>()

    override fun sessionUserId(): String? = session

    override suspend fun write(requestId: String, request: JsonObject): WriteOutcome = writeNow(requestId, request)

    @Synchronized
    private fun writeNow(requestId: String, request: JsonObject): WriteOutcome {
        if (!reachable) return WriteOutcome.Unreachable
        failWith?.let { return WriteOutcome.Refused(it) }
        received += requestId to request
        val answer = judge(requestId, request) ?: return WriteOutcome.Refused(lastRefusal)
        if (loseNextAnswer) {
            loseNextAnswer = false
            return WriteOutcome.Unreachable
        }
        return writeOutcomeOf(answer)
    }

    /** Another device of the same account changes a row: its version goes up by one. */
    @Synchronized
    fun changeElsewhere(table: String, id: String, column: String, value: String) {
        val row = rows.getValue(table to id)
        rows[table to id] = JsonObject(row + (column to JsonPrimitive(value)) + ("server_version" to JsonPrimitive(row.version() + 1)))
    }

    /** The rows of [table] the server keeps. */
    @Synchronized
    fun rowsOf(table: String): List<JsonObject> = rows.filterKeys { it.first == table }.values.toList()

    private var lastRefusal = 400

    private fun JsonObject.version(): Long = getValue("server_version").jsonPrimitive.long

    private fun judge(requestId: String, request: JsonObject): String? {
        answers[requestId]?.let { (prior, answer) ->
            if (prior != request) lastRefusal = 400
            return answer.takeIf { prior == request }
        }
        val table = request.getValue("table_name").jsonPrimitive.content
        val rowData = request.getValue("row_data").jsonObject
        if (rowData["user_id"]?.jsonPrimitive?.content != session) {
            lastRefusal = 403
            return null
        }
        rowData["plant_id"]?.jsonPrimitive?.content?.let { plantId ->
            if (("plants" to plantId) !in rows) {
                lastRefusal = 409
                return null
            }
        }
        val key = table to rowData.getValue("id").jsonPrimitive.content
        val base = (request["base_version"] as? JsonPrimitive)?.longOrNull
        val current = rows[key]
        val answer = if ((base == null && current != null) || (base != null && current?.version() != base)) {
            answerJson("conflict", current)
        } else {
            val written = JsonObject((current ?: emptyMap()) + rowData + ("server_version" to JsonPrimitive((current?.version() ?: 0) + 1)))
            rows[key] = written
            answerJson("applied", written)
        }
        answers[requestId] = request to answer
        return answer
    }

    private fun answerJson(status: String, row: JsonObject?): String = buildJsonObject {
        put("status", status)
        put("server_version", row?.get("server_version") ?: JsonNull)
        put("row", row ?: JsonNull as JsonElement)
    }.toString()
}
