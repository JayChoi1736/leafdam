package app.leafdam.data

import kotlin.time.Instant
import kotlinx.serialization.json.JsonArray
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

/** Rows get created_at from 2027-01-11T23:00:00Z on, a millisecond apart, in the order they are created. */
private const val CREATED_FROM = 1799708400000L

/** Deletions get deleted_at from 2027-01-12T00:00:00Z on, a second apart. */
private const val DELETED_FROM = 1799712000000L

/**
 * rpc/sync_write and rpc/read_own_rows in memory, with the rules of the server's migrations: a
 * write applies only on the row's current version (null for a new row), every applied write raises
 * the version and brings a tombstoned row back, a delete (op delete, needs a base version) makes
 * a tombstone, every answer is kept under its request_id and
 * returned again for the same request, the same id with another request is refused (400), another
 * owner is refused (403), and a row under a plant the server does not have is refused (409,
 * 23503). A read gives the session's own rows, tombstones included. Deletion conflicts
 * (20261221150000_delete_conflicts.sql): a write under a deleted plant is a conflict naming the
 * plant; a plant's deletion applies only when its `children` name every live record with its
 * version, and then deletes them with it; bringing a plant back brings back what was deleted with it.
 *
 * The server itself is a client with [session]; [client] gives more devices of their own, each
 * with its own session and connection, on the same rows.
 */
class FakeSyncServer(session: String?) : SyncServer {
    /** One device's way to the server: its own session and connection. */
    inner class Client(@Volatile var session: String?) : SyncServer {
        /** False: every request fails without reaching the server (airplane mode). */
        @Volatile
        var reachable = true

        override fun sessionUserId(): String? = session

        override suspend fun write(requestId: String, request: JsonObject): WriteOutcome =
            if (reachable && this@FakeSyncServer.reachable) writeNow(session, requestId, request) else WriteOutcome.Unreachable

        override suspend fun readOwnRows(): JsonObject? =
            if (reachable && this@FakeSyncServer.reachable) readNow(session) else null
    }

    private val own = Client(session)

    /** The session of the server's own client. */
    var session: String?
        get() = own.session
        set(value) {
            own.session = value
        }

    /** False: every request of every client fails without reaching the server (airplane mode). */
    @Volatile
    var reachable = true

    /** The next request reaches the server and is written, but its answer is lost on the way back (SYNC-03a). */
    @Volatile
    var loseNextAnswer = false

    /** The server answers every request with this HTTP error and writes nothing. */
    @Volatile
    var failWith: Int? = null

    /** A broken server: reads answer with every account's rows, not only the session's. */
    @Volatile
    var readsLeakOtherAccounts = false

    /** Every request that reached the server, in order: (request_id, request). */
    val received = mutableListOf<Pair<String, JsonObject>>()

    /** How many reads reached the server. */
    @Volatile
    var reads = 0
        private set

    /** The server's rows by (table, id), with their server_version and deleted_at. */
    val rows = mutableMapOf<Pair<String, String>, JsonObject>()

    private val answers = mutableMapOf<Pair<String?, String>, Pair<JsonObject, String>>()

    fun client(session: String?): Client = Client(session)

    override fun sessionUserId(): String? = own.sessionUserId()

    override suspend fun write(requestId: String, request: JsonObject): WriteOutcome = own.write(requestId, request)

    override suspend fun readOwnRows(): JsonObject? = own.readOwnRows()

    @Synchronized
    private fun writeNow(session: String?, requestId: String, request: JsonObject): WriteOutcome {
        failWith?.let { return WriteOutcome.Refused(it) }
        received += requestId to request
        val answer = judge(session, requestId, request) ?: return WriteOutcome.Refused(lastRefusal)
        if (loseNextAnswer) {
            loseNextAnswer = false
            return WriteOutcome.Unreachable
        }
        return writeOutcomeOf(answer)
    }

    @Synchronized
    private fun readNow(session: String?): JsonObject? {
        if (failWith != null || session == null) return null
        reads++
        return buildJsonObject {
            for (table in listOf("plants", "watering_schedules", "care_events", "growth_records", "growth_photos")) {
                val mine = rows.filterKeys { it.first == table }.values
                    .filter { readsLeakOtherAccounts || it["user_id"]?.jsonPrimitive?.content == session }
                    .sortedBy { it.getValue("id").jsonPrimitive.content }
                    .map { JsonObject(mapOf("deleted_at" to JsonNull) + it) }
                put(table, JsonArray(mine))
            }
        }
    }

    /** Another device of the same account changes a row: its version goes up by one. */
    @Synchronized
    fun changeElsewhere(table: String, id: String, column: String, value: String) {
        val row = rows.getValue(table to id)
        rows[table to id] = JsonObject(row + (column to JsonPrimitive(value)) + ("server_version" to JsonPrimitive(row.version() + 1)))
    }

    /** Another device deletes a row (sync_write op delete): a tombstone with the next version. */
    @Synchronized
    fun deleteElsewhere(table: String, id: String) {
        tombstone(table to id, nextDeletedAt())
    }

    /** Another device deletes a plant with everything under it, as sync_write does for a plant deletion that knew all of it (CF-3). */
    @Synchronized
    fun deletePlantElsewhere(id: String) {
        val at = nextDeletedAt()
        liveUnder(id, withPhotos = true).forEach { tombstone(it, at) }
        tombstone("plants" to id, at)
    }

    /** The rows of [table] the server keeps. */
    @Synchronized
    fun rowsOf(table: String): List<JsonObject> = rows.filterKeys { it.first == table }.values.toList()

    private var lastRefusal = 400

    /** Rows created so far; each new row's created_at is a millisecond later than the one before. */
    private var created = 0L

    /** Deletions so far; each one's deleted_at is a second later, so rows deleted together share one and no others do. */
    private var deletions = 0L

    private fun nextDeletedAt(): String = Instant.fromEpochMilliseconds(DELETED_FROM + 1_000 * ++deletions).toString()

    private fun JsonObject.version(): Long = getValue("server_version").jsonPrimitive.long

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private fun tombstone(key: Pair<String, String>, at: String) {
        val row = rows.getValue(key)
        rows[key] = JsonObject(row + ("deleted_at" to JsonPrimitive(at)) + ("server_version" to JsonPrimitive(row.version() + 1)))
    }

    /** The live schedules, care events and growth records of plant [plantId] (and their photos), by key. */
    private fun liveUnder(plantId: String, withPhotos: Boolean): List<Pair<String, String>> {
        val records = rows.filter { (key, row) -> key.first in CHILD_TABLES && row.text("plant_id") == plantId && row.text("deleted_at") == null }.keys
        val recordIds = records.filter { it.first == "growth_records" }.map { it.second }.toSet()
        val photos = if (!withPhotos) emptyList() else {
            rows.filter { (key, row) -> key.first == "growth_photos" && row.text("record_id") in recordIds && row.text("deleted_at") == null }.keys
        }
        return photos + records
    }

    /** The plant a row of [table] hangs under, by its own plant_id or its record's: the one [rowData] names, else the stored row's. */
    private fun plantOf(table: String, rowData: JsonObject, current: JsonObject?): String? = when (table) {
        "plants" -> null
        "growth_photos" -> (rowData.text("record_id") ?: current?.text("record_id"))?.let { rows["growth_records" to it]?.text("plant_id") }
        else -> rowData.text("plant_id") ?: current?.text("plant_id")
    }

    private fun judge(session: String?, requestId: String, request: JsonObject): String? {
        answers[session to requestId]?.let { (prior, answer) ->
            if (prior != request) lastRefusal = 400
            return answer.takeIf { prior == request }
        }
        val table = request.getValue("table_name").jsonPrimitive.content
        val rowData = request.getValue("row_data").jsonObject
        if (session == null || rowData["user_id"]?.jsonPrimitive?.content != session) {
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
        val delete = request["op"]?.jsonPrimitive?.content == "delete"
        val children = request["children"]?.takeIf { it !is JsonNull }
        if ((delete && base == null) || (children != null && (table != "plants" || !delete))) {
            lastRefusal = 400
            return null
        }
        val current = rows[key]
        val plant = plantOf(table, rowData, current)?.let { rows["plants" to it] }
        val liveChildren = if (table == "plants" && delete && current != null && current.text("deleted_at") == null) {
            "children" to buildJsonObject {
                for (child in CHILD_TABLES) {
                    put(child, JsonArray(liveUnder(key.second, withPhotos = false).filter { it.first == child }.sortedBy { it.second }.map { rows.getValue(it) }))
                }
            }
        } else {
            null
        }
        val answer = when {
            plant?.text("deleted_at") != null -> answerJson("conflict", current, "plant" to plant)
            (base == null && current != null) || (base != null && current?.version() != base) ->
                answerJson("conflict", current, *listOfNotNull(liveChildren).toTypedArray())
            liveChildren != null && !knowsAllLive(key.second, children?.jsonObject) -> answerJson("conflict", current, liveChildren)
            else -> {
                if (delete) {
                    val at = nextDeletedAt()
                    if (table == "plants") liveUnder(key.second, withPhotos = true).forEach { tombstone(it, at) }
                    tombstone(key, at)
                } else {
                    val revivedFrom = current?.text("deleted_at")?.takeIf { table == "plants" }
                    rows[key] = JsonObject(
                        (current ?: mapOf("created_at" to JsonPrimitive(Instant.fromEpochMilliseconds(CREATED_FROM + ++created).toString()))) +
                            rowData + ("server_version" to JsonPrimitive((current?.version() ?: 0) + 1)) + ("deleted_at" to JsonNull),
                    )
                    // A plant comes back with what was deleted together with it (the same deleted_at).
                    if (revivedFrom != null) {
                        val recordIds = rows.filter { (k, row) -> k.first == "growth_records" && row.text("plant_id") == key.second }.keys.map { it.second }
                        for ((k, row) in rows.entries.toList()) {
                            val under = if (k.first == "growth_photos") row.text("record_id") in recordIds else k.first in CHILD_TABLES && row.text("plant_id") == key.second
                            if (under && row.text("deleted_at") == revivedFrom) {
                                rows[k] = JsonObject(row + ("deleted_at" to JsonNull) + ("server_version" to JsonPrimitive(row.version() + 1)))
                            }
                        }
                    }
                }
                answerJson("applied", rows.getValue(key))
            }
        }
        answers[session to requestId] = request to answer
        return answer
    }

    /** Whether [children] names every live record of plant [plantId] with its version; names of rows that are not live do not matter. */
    private fun knowsAllLive(plantId: String, children: JsonObject?): Boolean = liveUnder(plantId, withPhotos = false).all { (child, id) ->
        (children?.get(child) as? JsonObject)?.get(id)?.jsonPrimitive?.longOrNull == rows.getValue(child to id).version()
    }

    private fun answerJson(status: String, row: JsonObject?, vararg more: Pair<String, JsonElement>): String = buildJsonObject {
        put("status", status)
        put("server_version", row?.get("server_version") ?: JsonNull)
        put("row", row ?: JsonNull as JsonElement)
        more.forEach { (name, value) -> put(name, value) }
    }.toString()
}

private val CHILD_TABLES = listOf("watering_schedules", "care_events", "growth_records")
