package app.leafdam.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * One row of rpc/read_own_rows in the device's terms (docs/sync-pull.md). [entity] holds the row's
 * values with placeholder local keys (0, ""), filled in when the row is written. [plantId] is the
 * server id of the plant the row hangs under, null for a plant and for a photo, which hangs under a
 * growth record ([ServerPhoto.recordId]). [deleted]: the server keeps a tombstone (`deleted_at`).
 * [createdAt] is when the server first got the row, if it said.
 */
internal class ServerRow<T>(
    val id: String,
    val userId: String,
    val version: Long,
    val deleted: Boolean,
    val plantId: String?,
    val createdAt: Long?,
    val entity: T,
)

/**
 * A photo row of rpc/read_own_rows: the server id of its growth record, whether its object is up
 * (`upload_state`), where that object is (`object_path`, null while none is up), and its metadata
 * with placeholder local keys. The picker URI never leaves the device that took the photo, so a
 * photo from the server has none.
 */
internal data class ServerPhoto(val recordId: String, val uploaded: Boolean, val objectPath: String?, val entity: GrowthPhotoEntity)

/** Every row of an account as the server answered, per table. */
internal class ServerSnapshot(
    val plants: List<ServerRow<PlantEntity>>,
    val schedules: List<ServerRow<WateringScheduleEntity>>,
    val events: List<ServerRow<WateringEventEntity>>,
    val growthRecords: List<ServerRow<GrowthRecordEntity>>,
    val photos: List<ServerRow<ServerPhoto>>,
    /** Rows left out because a column was missing or could not be read. */
    val unreadable: Int,
    /** Fertilizing and repotting schedules, both tables; [CareScheduleEntity.careType] tells which. */
    val careSchedules: List<ServerRow<CareScheduleEntity>> = emptyList(),
    val careCompletions: List<ServerRow<CareCompletionEntity>> = emptyList(),
)

/** What one pull changed on this device. */
data class PullResult(
    /** Rows added, or changed to the server's newer version. */
    val written: Int,
    /** Rows the server deleted (tombstones) taken off this device, a plant with everything under it as one. */
    val removed: Int,
    /** Rows the server changed or deleted that this device still has an unsent change of: left as they are (CF-1, CF-2). */
    val heldBack: Int,
    /** Photos of growth records taken off this device; nothing references their files any more. */
    val droppedPhotoIds: List<String>,
) {
    val changed: Boolean get() = written + removed > 0
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

private fun JsonObject.required(key: String): String = checkNotNull(text(key)) { "$key is missing" }

private fun dayOf(date: String): Long = LocalDate.parse(date).toEpochDays()

private fun millisOf(time: String): Long = Instant.parse(time).toEpochMilliseconds()

/** Reads rpc/read_own_rows; a row that cannot be read is left out and counted. */
internal fun serverSnapshotOf(answer: JsonObject): ServerSnapshot {
    var unreadable = 0
    fun <T> rows(table: SyncTable, read: (JsonObject) -> T): List<ServerRow<T>> =
        ((answer[table.stored] as? JsonArray) ?: emptyList()).mapNotNull { element ->
            try {
                val row = element.jsonObject
                ServerRow(
                    id = row.required("id"),
                    userId = row.required("user_id"),
                    version = row.required("server_version").toLong(),
                    deleted = row.text("deleted_at") != null,
                    plantId = if (table == SyncTable.PLANTS || table == SyncTable.PHOTOS) null else row.required("plant_id"),
                    createdAt = row.text("created_at")?.let(::millisOf),
                    entity = read(row),
                )
            } catch (e: Exception) {
                unreadable++
                null
            }
        }
    val plants = rows(SyncTable.PLANTS, ::plantValues)
    val schedules = rows(SyncTable.SCHEDULES, ::scheduleValues)
    val events = rows(SyncTable.CARE_EVENTS, ::eventValues)
    val growthRecords = rows(SyncTable.GROWTH_RECORDS, ::growthValues)
    val photos = rows(SyncTable.PHOTOS, ::photoValues)
    val careSchedules = CareType.entries.flatMap { type -> rows(type.scheduleTable) { careScheduleValues(type, it) } }
    val careCompletions = rows(SyncTable.CARE_COMPLETIONS, ::careCompletionValues)
    return ServerSnapshot(plants, schedules, events, growthRecords, photos, unreadable, careSchedules, careCompletions)
}

/*
 * The values of a server row (or of the `row_data` a device sends, which uses the same columns) as
 * the device keeps them, with placeholder local keys (0, ""). They throw when a column is missing
 * or cannot be read.
 */

internal fun plantValues(row: JsonObject) = PlantEntity(name = row.required("name"), location = row.text("location"))

internal fun scheduleValues(row: JsonObject) =
    WateringScheduleEntity(0, row.required("interval_days").toInt(), dayOf(row.required("next_due_on")))

internal fun eventValues(row: JsonObject): WateringEventEntity {
    val recordedOn = row.text("recorded_on")?.let(::dayOf)
    val zone = row.text("recorded_zone_id")
    require((recordedOn == null) == (zone == null)) { "half a recorded date" }
    return WateringEventEntity(
        id = "",
        plantId = 0,
        occurredAtEpochMillis = millisOf(row.required("occurred_at")),
        kind = WateringEventKind.fromStored(row.required("kind")).stored,
        recordedEpochDay = recordedOn,
        recordedZoneId = zone,
        closedDueEpochDay = row.text("closed_due_on")?.let(::dayOf),
        dueAfterEpochDay = row.text("due_after_on")?.let(::dayOf),
        canceledAtEpochMillis = row.text("canceled_at")?.let(::millisOf),
        correctedAtEpochMillis = row.text("corrected_at")?.let(::millisOf),
    )
}

internal fun growthValues(row: JsonObject) = GrowthRecordEntity(
    id = "",
    plantId = 0,
    epochDay = dayOf(row.required("record_date")),
    memo = row.text("memo").orEmpty(),
    createdAtEpochMillis = millisOf(row.required("client_created_at")),
    updatedAtEpochMillis = row.text("client_updated_at")?.let(::millisOf),
)

internal fun photoValues(row: JsonObject) = ServerPhoto(
    recordId = row.required("record_id"),
    uploaded = row.required("upload_state") == "uploaded",
    objectPath = row.text("object_path"),
    entity = photoMetadataValues(row),
)

/** A photo's own metadata, the columns `data.json` keeps too (docs/export-format.md); no picker URI. */
internal fun photoMetadataValues(row: JsonObject) = GrowthPhotoEntity(
    id = "",
    recordId = "",
    sourceUri = "",
    mimeType = row.text("mime_type"),
    byteSize = row.required("byte_size").toLong(),
    addedAtEpochMillis = millisOf(row.required("client_added_at")),
)

/** A fertilizing or repotting schedule: the columns of a watering schedule, the type by its table. */
internal fun careScheduleValues(type: CareType, row: JsonObject) =
    CareScheduleEntity(0, type.stored, row.required("interval_days").toInt(), dayOf(row.required("next_due_on")))

internal fun careCompletionValues(row: JsonObject) = CareCompletionEntity(
    id = "",
    plantId = 0,
    careType = CareType.fromStored(row.required("care_type")).stored,
    occurredAtEpochMillis = millisOf(row.required("occurred_at")),
    recordedEpochDay = dayOf(row.required("recorded_on")),
    recordedZoneId = row.required("recorded_zone_id"),
    closedDueEpochDay = dayOf(row.required("closed_due_on")),
    dueAfterEpochDay = dayOf(row.required("due_after_on")),
    canceledAtEpochMillis = row.text("canceled_at")?.let(::millisOf),
)

internal fun rowValues(table: SyncTable, row: JsonObject): Any = when (table) {
    SyncTable.PLANTS -> plantValues(row)
    SyncTable.SCHEDULES -> scheduleValues(row)
    SyncTable.CARE_EVENTS -> eventValues(row)
    SyncTable.GROWTH_RECORDS -> growthValues(row)
    SyncTable.PHOTOS -> photoValues(row)
    SyncTable.FERTILIZING_SCHEDULES -> careScheduleValues(CareType.FERTILIZING, row)
    SyncTable.REPOTTING_SCHEDULES -> careScheduleValues(CareType.REPOTTING, row)
    SyncTable.CARE_COMPLETIONS -> careCompletionValues(row)
}

/** Whether a server row is a tombstone (`deleted_at`). */
internal fun JsonObject.isTombstone(): Boolean = text("deleted_at") != null

/**
 * True when a conflict [answer] of rpc/sync_write leaves nothing to choose, because the server
 * already has what [request] asked for: the row with exactly the values sent (another device made
 * the same change, as two devices closing the same watering on the same day move the schedule to
 * the same date, SYNC-05), or the row deleted that this request deletes. Values are compared as the
 * device reads them, so another time format is no difference; any other difference is one.
 */
internal fun alreadyOnServer(request: JsonObject, answer: String): Boolean = try {
    val row = Json.parseToJsonElement(answer).jsonObject["row"] as? JsonObject
    val table = SyncTable.entries.single { it.stored == request.required("table_name") }
    when {
        row == null -> false
        request.required("op") == SyncOp.DELETE.stored -> row.isTombstone()
        else -> !row.isTombstone() && rowValues(table, request.getValue("row_data").jsonObject) == rowValues(table, row)
    }
} catch (e: Exception) {
    false // an answer that cannot be read is left to the user
}

/** Writes server rows into the local tables whatever partition is shown: [applyServerRows] checks the owner itself. */
@Dao
internal interface PullDao {
    @Query("SELECT local_id FROM sync_rows WHERE table_name = :table AND server_id = :serverId")
    suspend fun localIdOf(table: String, serverId: String): String?

    @Query("SELECT EXISTS(SELECT 1 FROM sync_queue WHERE table_name = :table AND local_id = :localId)")
    suspend fun queued(table: String, localId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM sync_queue WHERE plant_id = :plantId)")
    suspend fun anythingQueuedUnder(plantId: Long): Boolean

    @Query("DELETE FROM sync_rows WHERE table_name = :table AND local_id = :localId")
    suspend fun forget(table: String, localId: String)

    @Insert
    suspend fun insertPlant(plant: PlantEntity): Long

    @Query("UPDATE plants SET name = :name, location = :location WHERE id = :id")
    suspend fun updatePlant(id: Long, name: String, location: String?)

    @Query("SELECT EXISTS(SELECT 1 FROM watering_schedules WHERE plant_id = :plantId)")
    suspend fun hasSchedule(plantId: Long): Boolean

    @Upsert
    suspend fun upsertSchedule(schedule: WateringScheduleEntity)

    @Query("DELETE FROM watering_schedules WHERE plant_id = :plantId")
    suspend fun deleteSchedule(plantId: Long)

    @Query("SELECT EXISTS(SELECT 1 FROM care_schedules WHERE plant_id = :plantId AND care_type = :careType)")
    suspend fun hasCareSchedule(plantId: Long, careType: String): Boolean

    @Upsert
    suspend fun upsertCareSchedule(schedule: CareScheduleEntity)

    @Query("DELETE FROM care_schedules WHERE plant_id = :plantId AND care_type = :careType")
    suspend fun deleteCareSchedule(plantId: Long, careType: String)

    @Query("SELECT plant_id FROM care_completions WHERE id = :id")
    suspend fun careCompletionPlant(id: String): Long?

    @Upsert
    suspend fun upsertCareCompletion(completion: CareCompletionEntity)

    @Query("DELETE FROM care_completions WHERE id = :id")
    suspend fun deleteCareCompletion(id: String)

    @Query("DELETE FROM care_completions WHERE plant_id = :plantId")
    suspend fun deleteCareCompletionsOfPlant(plantId: Long)

    @Query("DELETE FROM care_schedules WHERE plant_id = :plantId")
    suspend fun deleteCareSchedulesOfPlant(plantId: Long)

    @Query("SELECT plant_id FROM watering_events WHERE id = :id")
    suspend fun eventPlant(id: String): Long?

    @Upsert
    suspend fun upsertEvent(event: WateringEventEntity)

    @Query("DELETE FROM watering_events WHERE id = :id")
    suspend fun deleteEvent(id: String)

    @Query("SELECT plant_id FROM growth_records WHERE id = :id")
    suspend fun growthRecordPlant(id: String): Long?

    @Upsert
    suspend fun upsertGrowthRecord(record: GrowthRecordEntity)

    @Query("SELECT id FROM growth_photos WHERE record_id = :recordId")
    suspend fun photosOfRecord(recordId: String): List<String>

    @Query("DELETE FROM sync_rows WHERE table_name = 'growth_photos' AND local_id IN (SELECT id FROM growth_photos WHERE record_id = :recordId)")
    suspend fun forgetPhotosOfRecord(recordId: String)

    @Query("DELETE FROM growth_photos WHERE record_id = :recordId")
    suspend fun deletePhotosOfRecord(recordId: String)

    @Query("SELECT * FROM growth_photos WHERE id = :id")
    suspend fun photo(id: String): GrowthPhotoEntity?

    @Insert
    suspend fun insertPhoto(photo: GrowthPhotoEntity)

    @Query("UPDATE growth_photos SET mime_type = :mimeType, byte_size = :byteSize WHERE id = :id")
    suspend fun updatePhoto(id: String, mimeType: String?, byteSize: Long)

    /** The server's newer [version] of photo [localId], with the object path its metadata names now. */
    @Query("UPDATE sync_rows SET server_version = :version, object_path = :objectPath WHERE table_name = 'growth_photos' AND local_id = :localId")
    suspend fun confirmPhoto(localId: String, version: Long, objectPath: String?)

    @Query("DELETE FROM growth_photos WHERE id = :id")
    suspend fun deletePhoto(id: String)

    /** Whether something under growth record [recordId], its photo, waits to be sent. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sync_queue WHERE table_name = 'growth_photos' " +
            "AND local_id IN (SELECT id FROM growth_photos WHERE record_id = :recordId))",
    )
    suspend fun photoQueuedOf(recordId: String): Boolean

    @Query("DELETE FROM growth_records WHERE id = :id")
    suspend fun deleteGrowthRecord(id: String)

    @Query("SELECT id FROM growth_photos WHERE record_id IN (SELECT id FROM growth_records WHERE plant_id = :plantId)")
    suspend fun photosOfPlant(plantId: Long): List<String>

    /** The server ids of plant [plantId] and every record under it; call before the rows go. */
    @Query(
        "DELETE FROM sync_rows WHERE (table_name IN ('plants', 'watering_schedules', 'fertilizing_schedules', 'repotting_schedules') " +
            "AND local_id = CAST(:plantId AS TEXT)) " +
            "OR (table_name = 'care_events' AND local_id IN (SELECT id FROM watering_events WHERE plant_id = :plantId)) " +
            "OR (table_name = 'care_completions' AND local_id IN (SELECT id FROM care_completions WHERE plant_id = :plantId)) " +
            "OR (table_name = 'growth_records' AND local_id IN (SELECT id FROM growth_records WHERE plant_id = :plantId)) " +
            "OR (table_name = 'growth_photos' AND local_id IN (SELECT id FROM growth_photos WHERE record_id IN " +
            "(SELECT id FROM growth_records WHERE plant_id = :plantId)))",
    )
    suspend fun forgetPlant(plantId: Long)

    @Query("DELETE FROM growth_photos WHERE record_id IN (SELECT id FROM growth_records WHERE plant_id = :plantId)")
    suspend fun deletePhotosOfPlant(plantId: Long)

    @Query("DELETE FROM growth_records WHERE plant_id = :plantId")
    suspend fun deleteGrowthRecordsOfPlant(plantId: Long)

    @Query("DELETE FROM watering_events WHERE plant_id = :plantId")
    suspend fun deleteEventsOfPlant(plantId: Long)

    @Query("DELETE FROM plants WHERE id = :plantId")
    suspend fun deletePlant(plantId: Long)
}

/**
 * Deletes plant [plantId] here with everything under it: photo metadata, growth records, watering
 * history, care history and every schedule. The caller handles the photo files and server ids.
 */
internal suspend fun PullDao.deletePlantAndRecords(plantId: Long) {
    deletePhotosOfPlant(plantId)
    deleteGrowthRecordsOfPlant(plantId)
    deleteEventsOfPlant(plantId)
    deleteSchedule(plantId)
    deleteCareCompletionsOfPlant(plantId)
    deleteCareSchedulesOfPlant(plantId)
    deletePlant(plantId)
}

/** True when the server's [version] is newer than [known], the version this device last saw (null: none). */
private fun newer(known: Long?, version: Long) = known == null || version > known

/**
 * [userId]'s rows only, tombstones first (a deleted row frees its place before a live one takes it),
 * then in the order the server first got them: new plants get local numbers in that order, so a new
 * device lists them as the device that made them does.
 */
private fun <T> List<ServerRow<T>>.of(userId: String) = filter { it.userId == userId }
    .sortedWith(compareByDescending<ServerRow<T>> { it.deleted }.thenBy(nullsLast()) { it.createdAt }.thenBy { it.id })

/**
 * Brings [rows], read with [userId]'s session, into [userId]'s partition in one transaction
 * (docs/sync-pull.md). A row is written only when the server's `server_version` is newer than the
 * one this device last saw, and only when this device has no unsent change of it: such a row keeps
 * this device's value and known version, so its change still meets the server's version check
 * (CF-1, CF-2). A tombstone takes the row off this device and is never written back as a live row;
 * a deleted plant goes with everything under it, unless something under it waits to be sent: then
 * the plant and every record under it stay as they are until the user picks (CF-3). Rows of another
 * account, rows under a plant this device does not have for [userId], and rows already known for
 * another account are skipped. Nothing is queued: what came from the server is not sent back.
 */
internal suspend fun LeafdamDatabase.applyServerRows(userId: String, rows: ServerSnapshot): PullResult = write { writeServerRows(userId, rows) }

/** [applyServerRows] inside the caller's write transaction. */
internal suspend fun LeafdamDatabase.writeServerRows(userId: String, rows: ServerSnapshot): PullResult {
    val sync = syncDao()
    val pull = pullDao()
    var written = 0
    var removed = 0
    var heldBack = 0
    val dropped = mutableListOf<String>()
    // Plants the server deleted while this device still has something of them to send (CF-3).
    val held = mutableSetOf<Long>()

    /** The local plant of [userId] that server plant [serverPlantId] is, or null. */
    suspend fun ownPlant(serverPlantId: String?): Long? = serverPlantId
        ?.let { pull.localIdOf(SyncTable.PLANTS.stored, it) }?.toLong()
        ?.takeIf { sync.plantOwner(it) == userId }

    for (row in rows.plants.of(userId)) {
        val local = pull.localIdOf(SyncTable.PLANTS.stored, row.id)?.toLong()
        val key = local.toString()
        when {
            local == null -> if (!row.deleted) {
                val id = pull.insertPlant(row.entity.copy(id = 0, userId = userId))
                sync.insertRow(SyncRowEntity(SyncTable.PLANTS.stored, id.toString(), row.id, row.version))
                written++
            }
            sync.plantOwner(local) != userId -> Unit
            row.deleted -> if (pull.anythingQueuedUnder(local)) {
                heldBack++
                held += local
            } else {
                dropped += pull.photosOfPlant(local)
                pull.forgetPlant(local)
                pull.deletePlantAndRecords(local)
                removed++
            }
            !newer(sync.row(SyncTable.PLANTS.stored, key)?.serverVersion, row.version) -> Unit
            pull.queued(SyncTable.PLANTS.stored, key) -> heldBack++
            else -> {
                pull.updatePlant(local, row.entity.name, row.entity.location)
                sync.confirm(SyncTable.PLANTS.stored, key, row.version)
                written++
            }
        }
    }

    /** One schedule per plant in each schedule table, keyed locally by the plant. */
    suspend fun <T> schedules(
        table: SyncTable,
        serverRows: List<ServerRow<T>>,
        has: suspend (plant: Long) -> Boolean,
        put: suspend (plant: Long, values: T) -> Unit,
        delete: suspend (plant: Long) -> Unit,
    ) {
        for (row in serverRows.of(userId)) {
            val plant = ownPlant(row.plantId)?.takeIf { it !in held } ?: continue
            val key = plant.toString()
            val known = sync.row(table.stored, key)
            when {
                known == null -> if (!row.deleted && !has(plant) && pull.localIdOf(table.stored, row.id) == null) {
                    put(plant, row.entity)
                    sync.insertRow(SyncRowEntity(table.stored, key, row.id, row.version))
                    written++
                }
                known.serverId != row.id -> Unit // another server schedule is this plant's; a deleted one came first and freed it
                row.deleted -> if (pull.queued(table.stored, key)) {
                    heldBack++
                } else {
                    delete(plant)
                    pull.forget(table.stored, key)
                    removed++
                }
                !newer(known.serverVersion, row.version) -> Unit
                pull.queued(table.stored, key) -> heldBack++
                else -> {
                    put(plant, row.entity)
                    sync.confirm(table.stored, key, row.version)
                    written++
                }
            }
        }
    }

    /** Records under a plant keyed locally by their own id: watering events and care completions. */
    suspend fun <T> records(
        table: SyncTable,
        serverRows: List<ServerRow<T>>,
        plantOf: suspend (localId: String) -> Long?,
        put: suspend (localId: String, plant: Long, values: T) -> Unit,
        delete: suspend (localId: String) -> Unit,
    ) {
        for (row in serverRows.of(userId)) {
            val local = pull.localIdOf(table.stored, row.id)
            if (local == null) {
                val plant = ownPlant(row.plantId)
                if (row.deleted || plant == null || plant in held) continue
                val id = if (plantOf(row.id) == null) row.id else newUuid()
                put(id, plant, row.entity)
                sync.insertRow(SyncRowEntity(table.stored, id, row.id, row.version))
                written++
                continue
            }
            val plant = plantOf(local)?.takeIf { it !in held } ?: continue
            when {
                sync.plantOwner(plant) != userId -> Unit
                row.deleted -> if (pull.queued(table.stored, local)) {
                    heldBack++
                } else {
                    delete(local)
                    pull.forget(table.stored, local)
                    removed++
                }
                !newer(sync.row(table.stored, local)?.serverVersion, row.version) || ownPlant(row.plantId) != plant -> Unit
                pull.queued(table.stored, local) -> heldBack++
                else -> {
                    put(local, plant, row.entity)
                    sync.confirm(table.stored, local, row.version)
                    written++
                }
            }
        }
    }

    schedules(SyncTable.SCHEDULES, rows.schedules, pull::hasSchedule, { plant, values -> pull.upsertSchedule(values.copy(plantId = plant)) }, pull::deleteSchedule)
    for (type in CareType.entries) {
        schedules(
            type.scheduleTable,
            rows.careSchedules.filter { it.entity.careType == type.stored },
            { plant -> pull.hasCareSchedule(plant, type.stored) },
            { plant, values -> pull.upsertCareSchedule(values.copy(plantId = plant)) },
            { plant -> pull.deleteCareSchedule(plant, type.stored) },
        )
    }
    records(SyncTable.CARE_EVENTS, rows.events, pull::eventPlant, { id, plant, values -> pull.upsertEvent(values.copy(id = id, plantId = plant)) }, pull::deleteEvent)
    records(
        SyncTable.CARE_COMPLETIONS,
        rows.careCompletions,
        pull::careCompletionPlant,
        { id, plant, values -> pull.upsertCareCompletion(values.copy(id = id, plantId = plant)) },
        pull::deleteCareCompletion,
    )

    for (row in rows.growthRecords.of(userId)) {
        val table = SyncTable.GROWTH_RECORDS.stored
        val local = pull.localIdOf(table, row.id)
        if (local == null) {
            val plant = ownPlant(row.plantId)
            if (row.deleted || plant == null || plant in held) continue
            val id = if (pull.growthRecordPlant(row.id) == null) row.id else newUuid()
            pull.upsertGrowthRecord(row.entity.copy(id = id, plantId = plant))
            sync.insertRow(SyncRowEntity(table, id, row.id, row.version))
            written++
            continue
        }
        val plant = pull.growthRecordPlant(local)?.takeIf { it !in held } ?: continue
        when {
            sync.plantOwner(plant) != userId -> Unit
            row.deleted -> if (pull.queued(table, local) || pull.photoQueuedOf(local)) {
                heldBack++
            } else {
                dropped += pull.photosOfRecord(local)
                pull.forgetPhotosOfRecord(local)
                pull.deletePhotosOfRecord(local)
                pull.deleteGrowthRecord(local)
                pull.forget(table, local)
                removed++
            }
            !newer(sync.row(table, local)?.serverVersion, row.version) || ownPlant(row.plantId) != plant -> Unit
            pull.queued(table, local) -> heldBack++
            else -> {
                pull.upsertGrowthRecord(row.entity.copy(id = local, plantId = plant))
                sync.confirm(table, local, row.version)
                written++
            }
        }
    }

    // A photo hangs under a growth record. Only an uploaded one comes in: its object is on the server
    // and the file is fetched afterwards (ChangeQueue.fetchPhotos) from the path its metadata names, which
    // for a photo recorded before the photo storage migration may be other than <user_id>/<photo id>.
    // One photo per record, as on the server: tombstones go first, so a photo replaced elsewhere makes
    // room for its successor. Photos of a plant held for the user's pick stay as they are (CF-3).
    for (row in rows.photos.of(userId).sortedByDescending { it.deleted }) {
        val table = SyncTable.PHOTOS.stored
        val local = pull.localIdOf(table, row.id)
        if (local == null) {
            if (row.deleted || !row.entity.uploaded) continue
            val record = pull.localIdOf(SyncTable.GROWTH_RECORDS.stored, row.entity.recordId)
                ?.takeIf { id -> pull.growthRecordPlant(id)?.let { sync.plantOwner(it) == userId && it !in held } == true } ?: continue
            if (pull.photosOfRecord(record).isNotEmpty()) {
                heldBack++ // this device put another photo on the record and has not sent it yet
                continue
            }
            val id = if (pull.photo(row.id) == null) row.id else newUuid()
            pull.insertPhoto(row.entity.entity.copy(id = id, recordId = record))
            sync.insertRow(SyncRowEntity(table, id, row.id, row.version, row.entity.objectPath))
            written++
            continue
        }
        val photo = pull.photo(local) ?: continue // removed here; its removal waits to be sent
        val plant = pull.growthRecordPlant(photo.recordId)?.takeIf { it !in held } ?: continue
        when {
            sync.plantOwner(plant) != userId -> Unit
            row.deleted -> if (pull.queued(table, local)) {
                heldBack++
            } else {
                dropped += local
                pull.deletePhoto(local)
                pull.forget(table, local)
                removed++
            }
            !newer(sync.row(table, local)?.serverVersion, row.version) -> Unit
            pull.queued(table, local) -> heldBack++
            else -> {
                pull.updatePhoto(local, row.entity.entity.mimeType, row.entity.entity.byteSize)
                pull.confirmPhoto(local, row.version, row.entity.objectPath)
                written++
            }
        }
    }
    return PullResult(written, removed, heldBack, dropped)
}
