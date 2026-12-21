package app.leafdam.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Why a file was refused. Nothing was written. */
enum class RestoreRefusal {
    /** Not a leafdam export, or damaged or changed: unreadable ZIP, no or bad manifest, a hash or size that differs, a missing or extra entry, rows that cannot be read. */
    DAMAGED,

    /** A leafdam export of a format_version this app does not read. */
    UNSUPPORTED_VERSION,

    /** The manifest's account_hash is not the signed-in account's. */
    OTHER_ACCOUNT,

    /** The file could not be read again or the device could not store it. */
    FAILED,
}

/** What became of a restore (docs/export-format.md). */
sealed interface RestoreOutcome {
    /**
     * [added]: rows written, every table counted (plants and photos included). [plants], [photos]: how many of
     * those are plants and photos. [kept]: rows of the file left as they are on this device (already here, or
     * under a plant or record that could not take them). [photosWithoutFile]: photos the file lists without a
     * file (`"file": null`) that this device does not have; they are not restored.
     */
    data class Restored(val plants: Int, val photos: Int, val added: Int, val kept: Int, val photosWithoutFile: Int) : RestoreOutcome

    data class Refused(val reason: RestoreRefusal) : RestoreOutcome
}

/** One row of data.json: the file's id, the id of the plant it hangs under (null for a plant), its values with placeholder local keys (0, ""). */
internal class RestoreRow<T>(val id: String, val plantId: String?, val values: T)

/** A photo of data.json: [recordId] is its growth record's id in the file, [file] its ZIP path or null. */
internal class RestorePhoto(val id: String, val recordId: String, val file: String?, val values: GrowthPhotoEntity)

/** data.json read whole and checked: every reference resolves inside the file. */
internal class RestoreData(
    val plants: List<RestoreRow<PlantEntity>>,
    val schedules: List<RestoreRow<WateringScheduleEntity>>,
    /** Fertilizing and repotting schedules, both arrays; [CareScheduleEntity.careType] tells which. */
    val careSchedules: List<RestoreRow<CareScheduleEntity>>,
    val events: List<RestoreRow<WateringEventEntity>>,
    val careCompletions: List<RestoreRow<CareCompletionEntity>>,
    val growthRecords: List<RestoreRow<GrowthRecordEntity>>,
    val photos: List<RestorePhoto>,
)

/** What [restoreRows] wrote: the counts, and the local ids of the photo rows it inserted. */
internal class RestoreWrite(val restored: RestoreOutcome.Restored, val writtenPhotoIds: Set<String>)

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.integer(key: String): Long? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

/**
 * Checks an export's `manifest.json` text [manifest] (null: the ZIP has none) against [entries], every
 * other entry of the ZIP in ZIP order with its SHA-256 and size, for the account whose hash is
 * [accountHash] (docs/export-format.md "읽는 쪽이 확인할 것"). The first failure wins: format, then
 * version (nothing else of another version is read), account, the file list, the entries. Null when
 * the file passes.
 */
fun checkExportManifest(manifest: String?, entries: List<ExportFile>, accountHash: String): RestoreRefusal? {
    val json = try {
        manifest?.let { Json.parseToJsonElement(it) } as? JsonObject
    } catch (e: Exception) {
        null
    } ?: return RestoreRefusal.DAMAGED
    if (json.string("format") != EXPORT_FORMAT) return RestoreRefusal.DAMAGED
    val version = json.integer("format_version") ?: return RestoreRefusal.DAMAGED
    if (version != EXPORT_FORMAT_VERSION.toLong()) return RestoreRefusal.UNSUPPORTED_VERSION
    val hash = json.string("account_hash") ?: return RestoreRefusal.DAMAGED
    if (hash != accountHash) return RestoreRefusal.OTHER_ACCOUNT
    val files = (json["files"] as? JsonArray ?: return RestoreRefusal.DAMAGED).map { element ->
        val file = element as? JsonObject ?: return RestoreRefusal.DAMAGED
        ExportFile(
            path = file.string("path") ?: return RestoreRefusal.DAMAGED,
            sha256 = file.string("sha256") ?: return RestoreRefusal.DAMAGED,
            byteSize = file.integer("byte_size") ?: return RestoreRefusal.DAMAGED,
        )
    }
    val listed = files.associateBy { it.path }
    if (listed.size != files.size || EXPORT_MANIFEST_PATH in listed || EXPORT_DATA_PATH !in listed) return RestoreRefusal.DAMAGED
    if (entries.size != files.size || entries.associateBy { it.path } != listed) return RestoreRefusal.DAMAGED
    return null
}

private val UUID_TEXT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/**
 * The value of [key] as a UUID: it becomes a server id and a photo's file name, and the server takes
 * only UUIDs. Lowercase only, as the app and the server write them: the server answers in lowercase,
 * and an id kept here in another case would not match it and come in a second time.
 */
private fun JsonObject.uuid(key: String): String {
    val value = string(key)
    require(value != null && UUID_TEXT.matches(value)) { "$key is not a UUID" }
    return value
}

/**
 * Reads `data.json` text [data] whole (docs/export-format.md); [files] are the paths the manifest
 * lists. Throws when the file cannot be restored as a whole: an array missing, a row a value reader
 * rejects, an id that is not a UUID or is listed twice in its array, or a reference that does not
 * resolve inside the file. Unknown keys are ignored. Every array keeps the file's order.
 */
internal fun restoreDataOf(data: String, files: Set<String>): RestoreData {
    val json = Json.parseToJsonElement(data).jsonObject

    /** The rows of [table]; with [plants], each hangs under one of them by `plant_id`. */
    fun <T> rows(table: SyncTable, plants: Set<String>?, read: (JsonObject) -> T): List<RestoreRow<T>> {
        val array = json[table.stored] as? JsonArray ?: error("${table.stored} is missing")
        val rows = array.map { element ->
            val row = element as? JsonObject ?: error("${table.stored} holds something that is not a row")
            val plantId = plants?.let { row.uuid("plant_id").also { id -> require(id in plants) { "${table.stored} names a plant the file lacks" } } }
            RestoreRow(row.uuid("id"), plantId, read(row))
        }
        require(rows.distinctBy { it.id }.size == rows.size) { "${table.stored} lists an id twice" }
        return rows
    }

    /** A schedule's id is its plant's id, as on the server. */
    fun <T> scheduleRows(table: SyncTable, plants: Set<String>, read: (JsonObject) -> T) =
        rows(table, plants, read).onEach { require(it.id == it.plantId) { "${table.stored} id differs from its plant_id" } }

    val plants = rows(SyncTable.PLANTS, null, ::plantValues)
    val plantIds = plants.mapTo(mutableSetOf()) { it.id }
    val schedules = scheduleRows(SyncTable.SCHEDULES, plantIds, ::scheduleValues)
    val careSchedules = CareType.entries.flatMap { type -> scheduleRows(type.scheduleTable, plantIds) { careScheduleValues(type, it) } }
    val events = rows(SyncTable.CARE_EVENTS, plantIds, ::eventValues)
    val careCompletions = rows(SyncTable.CARE_COMPLETIONS, plantIds, ::careCompletionValues)
    val growthRecords = rows(SyncTable.GROWTH_RECORDS, plantIds, ::growthValues)
    val recordIds = growthRecords.mapTo(mutableSetOf()) { it.id }
    val photos = rows(SyncTable.PHOTOS, null) { row ->
        val file = row["file"]?.takeIf { it !is JsonNull }?.let { row.string("file") ?: error("file is not a path") }
        RestorePhoto(row.uuid("id"), row.uuid("record_id"), file, photoMetadataValues(row))
    }.map { it.values }
    photos.forEach { photo ->
        require(photo.recordId in recordIds) { "a photo names a growth record the file lacks" }
        require(photo.file == null || (photo.file in files && photo.file != EXPORT_DATA_PATH)) { "a photo names a file the ZIP lacks" }
    }
    val named = photos.mapNotNull { it.file }
    require(named.toSet().size == named.size) { "two photos name the same file" }
    return RestoreData(plants, schedules, careSchedules, events, careCompletions, growthRecords, photos)
}

/**
 * Writes the rows of [data] for [userId] in one transaction, whatever partition is shown, and
 * queues each row it writes, so restored rows go to the server through the change queue
 * (docs/export-format.md). Only inserts: a row whose server id this device knows is kept as it is,
 * and so is everything under a plant that is not [userId]'s here. A new row keeps its server id
 * ([SyncRowEntity] with no version), so the same server id is never created twice. New plants get
 * local numbers in the file's order. [photoLocalIds] maps a photo's server id to the local id under
 * which its file is already stored; a photo with a file that is not in it is kept.
 */
internal suspend fun LeafdamDatabase.restoreRows(userId: String, data: RestoreData, photoLocalIds: Map<String, String>): RestoreWrite = write {
    val sync = syncDao()
    val pull = pullDao()
    var plants = 0
    var photos = 0
    var added = 0
    var kept = 0
    var photosWithoutFile = 0
    val writtenPhotoIds = mutableSetOf<String>()

    /** The local plant of [userId] that server plant [serverPlantId] is, or null. */
    suspend fun ownPlant(serverPlantId: String?): Long? = serverPlantId
        ?.let { pull.localIdOf(SyncTable.PLANTS.stored, it) }?.toLong()
        ?.takeIf { sync.plantOwner(it) == userId }

    for (row in data.plants) {
        if (pull.localIdOf(SyncTable.PLANTS.stored, row.id) != null) {
            kept++
            continue
        }
        val local = pull.insertPlant(row.values.copy(id = 0, userId = userId))
        val key = local.toString()
        sync.insertRow(SyncRowEntity(SyncTable.PLANTS.stored, key, row.id))
        queueChange(SyncTable.PLANTS, local, key)
        plants++
        added++
    }

    /** One schedule per plant in each schedule table, keyed locally by the plant. */
    suspend fun <T> schedules(table: SyncTable, rows: List<RestoreRow<T>>, has: suspend (plant: Long) -> Boolean, put: suspend (plant: Long, values: T) -> Unit) {
        for (row in rows) {
            val plant = ownPlant(row.plantId)
            val key = plant.toString()
            if (plant == null || sync.row(table.stored, key) != null || has(plant) || pull.localIdOf(table.stored, row.id) != null) {
                kept++
                continue
            }
            put(plant, row.values)
            sync.insertRow(SyncRowEntity(table.stored, key, row.id))
            queueChange(table, plant, key)
            added++
        }
    }

    /** Records under a plant keyed locally by their own id: the file's id unless a local row has it. */
    suspend fun <T> records(table: SyncTable, rows: List<RestoreRow<T>>, plantOf: suspend (localId: String) -> Long?, put: suspend (localId: String, plant: Long, values: T) -> Unit) {
        for (row in rows) {
            val plant = ownPlant(row.plantId)
            if (plant == null || pull.localIdOf(table.stored, row.id) != null) {
                kept++
                continue
            }
            val id = if (plantOf(row.id) == null) row.id else newUuid()
            put(id, plant, row.values)
            sync.insertRow(SyncRowEntity(table.stored, id, row.id))
            queueChange(table, plant, id)
            added++
        }
    }

    schedules(SyncTable.SCHEDULES, data.schedules, pull::hasSchedule) { plant, values -> pull.upsertSchedule(values.copy(plantId = plant)) }
    for (type in CareType.entries) {
        schedules(
            type.scheduleTable,
            data.careSchedules.filter { it.values.careType == type.stored },
            { plant -> pull.hasCareSchedule(plant, type.stored) },
            { plant, values -> pull.upsertCareSchedule(values.copy(plantId = plant)) },
        )
    }
    records(SyncTable.CARE_EVENTS, data.events, pull::eventPlant) { id, plant, values -> pull.upsertEvent(values.copy(id = id, plantId = plant)) }
    records(SyncTable.CARE_COMPLETIONS, data.careCompletions, pull::careCompletionPlant) { id, plant, values ->
        pull.upsertCareCompletion(values.copy(id = id, plantId = plant))
    }
    records(SyncTable.GROWTH_RECORDS, data.growthRecords, pull::growthRecordPlant) { id, plant, values ->
        pull.upsertGrowthRecord(values.copy(id = id, plantId = plant))
    }

    // One photo per record, as on the server: a record that already has one here keeps it.
    for (photo in data.photos) {
        if (pull.localIdOf(SyncTable.PHOTOS.stored, photo.id) != null) {
            kept++
            continue
        }
        if (photo.file == null) {
            photosWithoutFile++
            continue
        }
        val record = pull.localIdOf(SyncTable.GROWTH_RECORDS.stored, photo.recordId)
        val plant = record?.let { pull.growthRecordPlant(it) }?.takeIf { sync.plantOwner(it) == userId }
        val localId = photoLocalIds[photo.id]
        if (record == null || plant == null || pull.photosOfRecord(record).isNotEmpty() || localId == null || pull.photo(localId) != null) {
            kept++
            continue
        }
        pull.insertPhoto(photo.values.copy(id = localId, recordId = record))
        sync.insertRow(SyncRowEntity(SyncTable.PHOTOS.stored, localId, photo.id))
        queueChange(SyncTable.PHOTOS, plant, localId)
        writtenPhotoIds += localId
        photos++
        added++
    }
    RestoreWrite(RestoreOutcome.Restored(plants, photos, added, kept, photosWithoutFile), writtenPhotoIds)
}
