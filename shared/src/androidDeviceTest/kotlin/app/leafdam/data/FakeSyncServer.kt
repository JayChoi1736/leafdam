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

    override suspend fun delete(photoId: String): Boolean {
        files.remove(photoId)
        return true
    }
}

/**
 * rpc/sync_write and rpc/read_own_rows in memory, with the rules of the server's migrations: every
 * applied write raises the row's server_version, and its content_version with it when a value of
 * the row changed (a deletion, or a plant's return bringing the row back, changes none); a write
 * applies to a live row on any version from its content_version on (null for a new row), to a
 * tombstone only on its exact version, and brings a tombstoned row back; a delete (op delete, needs
 * a base version) makes a tombstone, every answer is kept under its request_id and
 * returned again for the same request, the same id with another request is refused (400), another
 * owner is refused (403), and a row under a plant the server does not have is refused (409,
 * 23503). A read gives the session's own rows, tombstones included. Deletion conflicts
 * (20261221150000_delete_conflicts.sql): a write under a deleted plant is a conflict naming the
 * plant; a plant's deletion applies only when its `children` name every live record with a
 * version from its content_version on, and then deletes them with it; bringing a plant back brings
 * back what was deleted with it.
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

    /** The server answers photo metadata writes (growth_photos) with this HTTP error and writes nothing; other writes go through. */
    @Volatile
    var failPhotoWritesWith: Int? = null

    /** The server answers plant writes (plants) with this HTTP error and writes nothing; other writes go through. */
    @Volatile
    var failPlantWritesWith: Int? = null

    /** Runs once, right after the server next writes a plant: another device acting the moment a plant is back. */
    @Volatile
    var afterNextPlantWrite: (() -> Unit)? = null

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
        if (request["table_name"]?.jsonPrimitive?.content == "growth_photos") failPhotoWritesWith?.let { return WriteOutcome.Refused(it) }
        if (request["table_name"]?.jsonPrimitive?.content == "plants") failPlantWritesWith?.let { return WriteOutcome.Refused(it) }
        received += requestId to request
        val answer = judge(session, requestId, request) ?: return WriteOutcome.Refused(lastRefusal)
        if (request["table_name"]?.jsonPrimitive?.content == "plants") {
            afterNextPlantWrite?.let {
                afterNextPlantWrite = null
                it()
            }
        }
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
            for (table in listOf("plants", "watering_schedules", "care_events", "growth_records", "growth_photos") + CARE_TABLES) {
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
    fun changeElsewhere(table: String, id: String, column: String, value: String) = changeElsewhere(table, id, column, JsonPrimitive(value))

    /** Another device of the same account changes a number of a row: its version goes up by one. */
    @Synchronized
    fun changeElsewhere(table: String, id: String, column: String, value: Int) = changeElsewhere(table, id, column, JsonPrimitive(value))

    @Synchronized
    private fun changeElsewhere(table: String, id: String, column: String, value: JsonPrimitive) {
        rows[table to id] = written(rows.getValue(table to id), mapOf(column to value))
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
            put("content_version", 1)
            put("deleted_at", JsonNull)
        }
    }

    private var lastRefusal = 400

    /** Rows created so far; each new row's created_at is a millisecond later than the one before. */
    private var created = 0L

    /** Deletions so far; each one's deleted_at is a second later, so rows deleted together share one and no others do. */
    private var deletions = 0L

    private fun nextDeletedAt(): String = Instant.fromEpochMilliseconds(DELETED_FROM + 1_000 * ++deletions).toString()

    private fun JsonObject.version(): Long = getValue("server_version").jsonPrimitive.long

    private fun JsonObject.contentVersion(): Long = getValue("content_version").jsonPrimitive.long

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /**
     * [row] written with [values] and [deletedAt], as private.stamp_server_columns stamps it: the next
     * server_version, and content_version with it only when a value of the row changes.
     */
    private fun written(row: JsonObject, values: Map<String, JsonElement>, deletedAt: JsonElement = row["deleted_at"] ?: JsonNull): JsonObject {
        val next = row.version() + 1
        val changed = values.any { (column, value) -> column !in SERVER_COLUMNS && (row[column] ?: JsonNull) != value }
        return JsonObject(
            row + values + mapOf(
                "server_version" to JsonPrimitive(next),
                "content_version" to JsonPrimitive(if (changed) next else row.contentVersion()),
                "deleted_at" to deletedAt,
            ),
        )
    }

    /** Whether a write made on version [base] applies to this row: a live row from its content_version on, a tombstone only on its exact version. */
    private fun JsonObject.accepts(base: Long): Boolean =
        base <= version() && base >= (if (text("deleted_at") == null) contentVersion() else version())

    private fun tombstone(key: Pair<String, String>, at: String) {
        rows[key] = written(rows.getValue(key), emptyMap(), JsonPrimitive(at))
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
        if (table == "growth_photos" && !delete) photoRefusal(session, key.second, rowData)?.let {
            lastRefusal = it
            return null
        }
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
            (base == null && current != null) || (base != null && current?.accepts(base) != true) ->
                answerJson("conflict", current, *listOfNotNull(liveChildren).toTypedArray())
            liveChildren != null && !knowsAllLive(key.second, children?.jsonObject) -> answerJson("conflict", current, liveChildren)
            else -> {
                if (delete) {
                    val at = nextDeletedAt()
                    if (table == "plants") liveUnder(key.second, withPhotos = true).forEach { tombstone(it, at) }
                    tombstone(key, at)
                } else if (current == null) {
                    rows[key] = JsonObject(
                        mapOf("created_at" to JsonPrimitive(Instant.fromEpochMilliseconds(CREATED_FROM + ++created).toString())) + rowData +
                            mapOf("server_version" to JsonPrimitive(1), "content_version" to JsonPrimitive(1), "deleted_at" to JsonNull),
                    )
                } else {
                    val revivedFrom = current.text("deleted_at")?.takeIf { table == "plants" }
                    rows[key] = written(current, rowData, JsonNull)
                    // A plant comes back with what was deleted together with it (the same deleted_at); an
                    // uploaded photo only while its object is still there.
                    if (revivedFrom != null) {
                        val recordIds = rows.filter { (k, row) -> k.first == "growth_records" && row.text("plant_id") == key.second }.keys.map { it.second }
                        for ((k, row) in rows.entries.toList()) {
                            val under = if (k.first == "growth_photos") row.text("record_id") in recordIds else k.first in CHILD_TABLES && row.text("plant_id") == key.second
                            val objectGone = k.first == "growth_photos" && row.text("upload_state") == "uploaded" &&
                                (row.text("object_path") ?: "${row.text("user_id")}/${k.second}") !in objects
                            if (under && row.text("deleted_at") == revivedFrom && !objectGone) rows[k] = written(row, emptyMap(), JsonNull)
                        }
                    }
                }
                answerJson("applied", rows.getValue(key))
            }
        }
        answers[session to requestId] = request to answer
        return answer
    }

    /** Whether [children] names every live record of plant [plantId] with a version it is written on; names of rows that are not live do not matter. */
    private fun knowsAllLive(plantId: String, children: JsonObject?): Boolean = liveUnder(plantId, withPhotos = false).all { (child, id) ->
        (children?.get(child) as? JsonObject)?.get(id)?.jsonPrimitive?.longOrNull?.let { rows.getValue(child to id).accepts(it) } == true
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

    private fun answerJson(status: String, row: JsonObject?, vararg more: Pair<String, JsonElement>): String = buildJsonObject {
        put("status", status)
        put("server_version", row?.get("server_version") ?: JsonNull)
        put("row", row ?: JsonNull as JsonElement)
        more.forEach { (name, value) -> put(name, value) }
    }.toString()
}

/** The fertilizing and repotting tables (20261221210000_care_schedules.sql): children of a plant like the three before them. */
private val CARE_TABLES = listOf("fertilizing_schedules", "repotting_schedules", "care_completions")

private val CHILD_TABLES = listOf("watering_schedules", "care_events", "growth_records") + CARE_TABLES

/** Columns the server sets itself; a write changing only these changes no value of the row. */
private val SERVER_COLUMNS = setOf("created_at", "updated_at", "server_version", "content_version", "deleted_at")
