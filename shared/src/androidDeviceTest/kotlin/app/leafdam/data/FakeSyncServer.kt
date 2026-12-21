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

/** The photo bucket's size limit (the photo_storage migration). */
private const val BUCKET_LIMIT = 20L * 1024 * 1024

/** Photo files kept in memory: a device's files for tests that do not look at real ones. */
class MemoryPhotoFiles : PhotoFiles {
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    override suspend fun read(photoId: String): ByteArray? = files[photoId]?.copyOf()

    override suspend fun has(photoId: String): Boolean = files.containsKey(photoId)

    override suspend fun store(photoId: String, bytes: ByteArray): Boolean {
        files.putIfAbsent(photoId, bytes.copyOf())
        return true
    }
}

/**
 * rpc/sync_write and rpc/read_own_rows in memory, with the rules of the server's migrations: a
 * write applies only on the row's current version (null for a new row), every applied write raises
 * the version and brings a tombstoned row back, a delete (op delete, needs a base version) makes
 * a tombstone, every answer is kept under its request_id and
 * returned again for the same request, the same id with another request is refused (400), another
 * owner is refused (403), and a row under a plant the server does not have is refused (409,
 * 23503). A read gives the session's own rows, tombstones included.
 *
 * Photo objects live in [objects] by path, with the private bucket's rules: only the session's own
 * folder (`<user_id>/`), images up to 20 MiB, never overwritten. Photo metadata follows
 * [photoRefusal]: uploaded only with its object (else 400), and a record has one live photo (else 409).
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

        private val up get() = reachable && this@FakeSyncServer.reachable

        override fun sessionUserId(): String? = session

        override suspend fun write(requestId: String, request: JsonObject): WriteOutcome =
            if (up) writeNow(session, requestId, request) else WriteOutcome.Unreachable

        override suspend fun readOwnRows(): JsonObject? =
            if (up) readNow(session) else null

        override suspend fun uploadPhoto(path: String, bytes: ByteArray, mimeType: String?): PhotoUpload =
            if (up) uploadNow(session, path, bytes, mimeType) else PhotoUpload.Failed

        override suspend fun deletePhoto(path: String): Boolean = up && deleteNow(session, path)

        override suspend fun downloadPhoto(path: String): ByteArray? = if (up) downloadNow(session, path) else null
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

    override suspend fun uploadPhoto(path: String, bytes: ByteArray, mimeType: String?): PhotoUpload = own.uploadPhoto(path, bytes, mimeType)

    override suspend fun deletePhoto(path: String): Boolean = own.deletePhoto(path)

    override suspend fun downloadPhoto(path: String): ByteArray? = own.downloadPhoto(path)

    /** Photo objects in the bucket by path. */
    val objects = mutableMapOf<String, ByteArray>()

    /** Every upload that reached the bucket, by path, in order. */
    val uploads = mutableListOf<String>()

    /** Every photo download served, by path, in order. */
    val downloads = mutableListOf<String>()

    /** Uploads fail without reaching the bucket (a connection that drops on big requests). */
    @Volatile
    var uploadsFail = false

    /** The next upload is stored, but its answer is lost on the way back (PH-03a). */
    @Volatile
    var loseNextUploadAnswer = false

    /** Downloads get no answer. */
    @Volatile
    var downloadsFail = false

    @Synchronized
    private fun uploadNow(session: String?, path: String, bytes: ByteArray, mimeType: String?): PhotoUpload {
        if (uploadsFail) return PhotoUpload.Failed
        uploads += path
        if (session == null || !path.startsWith("$session/")) return PhotoUpload.Failed // 403: not the session's folder
        if (bytes.size > BUCKET_LIMIT) return PhotoUpload.Refused(PhotoRefusal.TOO_LARGE)
        if (mimeType?.startsWith("image/") != true) return PhotoUpload.Refused(PhotoRefusal.NOT_AN_IMAGE)
        objects.putIfAbsent(path, bytes.copyOf()) // never overwritten: a second upload is a duplicate
        if (loseNextUploadAnswer) {
            loseNextUploadAnswer = false
            return PhotoUpload.Failed
        }
        return PhotoUpload.Stored
    }

    /** As the Storage API: another account's object is refused like a missing one, and both count as gone. */
    @Synchronized
    private fun deleteNow(session: String?, path: String): Boolean {
        if (session != null && path.startsWith("$session/")) objects.remove(path)
        return true
    }

    @Synchronized
    private fun downloadNow(session: String?, path: String): ByteArray? {
        if (downloadsFail || session == null || !path.startsWith("$session/")) return null
        return objects[path]?.copyOf()?.also { downloads += path }
    }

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
        val row = rows.getValue(table to id)
        rows[table to id] = JsonObject(
            row + ("deleted_at" to JsonPrimitive("2027-01-12T00:00:00+00:00")) + ("server_version" to JsonPrimitive(row.version() + 1)),
        )
    }

    /** The rows of [table] the server keeps. */
    @Synchronized
    fun rowsOf(table: String): List<JsonObject> = rows.filterKeys { it.first == table }.values.toList()

    /**
     * A photo of [userId]'s growth record [recordId] kept from before the photo storage migration:
     * its object at [path] (such as `<user_id>/<photo id>.jpg`) and metadata, version 1, naming it.
     */
    @Synchronized
    fun photoFromBefore(userId: String, id: String, recordId: String, path: String, bytes: ByteArray) {
        objects[path] = bytes.copyOf()
        rows["growth_photos" to id] = buildJsonObject {
            put("id", id)
            put("user_id", userId)
            put("record_id", recordId)
            put("mime_type", "image/jpeg")
            put("byte_size", bytes.size)
            put("client_added_at", "2026-12-20T00:00:00+00:00")
            put("upload_state", "uploaded")
            put("object_path", path)
            put("created_at", Instant.fromEpochMilliseconds(CREATED_FROM + ++created).toString())
            put("server_version", 1)
            put("deleted_at", JsonNull)
        }
    }

    private var lastRefusal = 400

    /** Rows created so far; each new row's created_at is a millisecond later than the one before. */
    private var created = 0L

    private fun JsonObject.version(): Long = getValue("server_version").jsonPrimitive.long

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
        if (delete && base == null) {
            lastRefusal = 400
            return null
        }
        val current = rows[key]
        if (table == "growth_photos" && !delete) photoRefusal(session, key.second, rowData)?.let {
            lastRefusal = it
            return null
        }
        val answer = if ((base == null && current != null) || (base != null && current?.version() != base)) {
            answerJson("conflict", current)
        } else {
            val written = if (delete) {
                JsonObject(
                    checkNotNull(current) + ("server_version" to JsonPrimitive(current.version() + 1)) +
                        ("deleted_at" to JsonPrimitive("2027-01-12T00:00:00+00:00")),
                )
            } else {
                JsonObject(
                    (current ?: mapOf("created_at" to JsonPrimitive(Instant.fromEpochMilliseconds(CREATED_FROM + ++created).toString()))) +
                        rowData + ("server_version" to JsonPrimitive((current?.version() ?: 0) + 1)) + ("deleted_at" to JsonNull),
                )
            }
            rows[key] = written
            answerJson("applied", written)
        }
        answers[session to requestId] = request to answer
        return answer
    }

    /**
     * The photo metadata rules of the migration: a path set now is <user_id>/<photo id>, a path already
     * on the row (a photo from before the migration) may stay, uploaded only with its object, one live
     * photo per record.
     */
    private fun photoRefusal(session: String?, id: String, rowData: JsonObject): Int? {
        val uploaded = rowData["upload_state"]?.jsonPrimitive?.content == "uploaded"
        val path = (rowData["object_path"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        val kept = (rows["growth_photos" to id]?.get("object_path") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        if (path != null && path != "$session/$id" && path != kept) return 400 // 23514
        if (uploaded && path !in objects) return 400 // 23514
        val record = rowData["record_id"]?.jsonPrimitive?.content ?: return null
        val otherLive = rows.any { (key, row) ->
            key.first == "growth_photos" && key.second != id && row["user_id"]?.jsonPrimitive?.content == session &&
                row["record_id"]?.jsonPrimitive?.content == record && (row["deleted_at"] ?: JsonNull) is JsonNull
        }
        return if (otherLive) 409 else null // 23505
    }

    private fun answerJson(status: String, row: JsonObject?): String = buildJsonObject {
        put("status", status)
        put("server_version", row?.get("server_version") ?: JsonNull)
        put("row", row ?: JsonNull as JsonElement)
    }.toString()
}
