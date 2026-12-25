package app.leafdam.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import app.leafdam.auth.AccountState
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The server table (rpc/sync_write `table_name`) a local row goes to. */
internal enum class SyncTable(val stored: String) {
    PLANTS("plants"),
    SCHEDULES("watering_schedules"),
    CARE_EVENTS("care_events"),
    GROWTH_RECORDS("growth_records"),

    /** Photo metadata; the photo's file goes to the private bucket first (docs/photo-storage.md). */
    PHOTOS("growth_photos"),

    /** Fertilizing and repotting schedules and their completions (V13, docs/care-schedules.md). */
    FERTILIZING_SCHEDULES("fertilizing_schedules"),
    REPOTTING_SCHEDULES("repotting_schedules"),
    CARE_COMPLETIONS("care_completions"),
    ;

    /** The care type whose schedules this table holds; null for every other table. */
    val careType: CareType? get() = CareType.entries.firstOrNull { it.scheduleTable == this }

    /** A schedule table: one row per plant, keyed here by the plant's local id and on the server by the plant's server id. */
    val isSchedule: Boolean get() = this == SCHEDULES || careType != null
}

/** Where a local change stands on its way to the server (docs/sync-push.md). A row with no state is on the server, or has no account. */
enum class SyncState(internal val stored: String) {
    /** Saved on this device, not sent yet. */
    WAITING("waiting"),

    /** The last try did not go through; it is tried again after a wait that doubles each time. */
    FAILED("failed"),

    /** The server kept another version of the row (CF-1, CF-2). Waits for the user; later changes of the row wait too. */
    CONFLICT("conflict"),

    /** The server refused it for good (only photos: [PhotoRefusal]). Not tried again until the user asks or changes the row. */
    REJECTED("rejected"),
}

/** What a queued change asks of the server (rpc/sync_write `op`): write the row as it is, or delete it (V11). */
internal enum class SyncOp(val stored: String) {
    UPSERT("upsert"),
    DELETE("delete"),
}

/**
 * The server id of a local row and the `server_version` the server last confirmed for it (V10).
 * [localId] is the row's local key as text (a plant's number). A schedule shares its plant's server
 * id: there is one per plant, and the server keys each table on its own. [objectPath] (V12) is,
 * for a photo the server listed, where its metadata says the object is; see [photoPath].
 */
@Entity(
    tableName = "sync_rows",
    primaryKeys = ["table_name", "local_id"],
    indices = [Index(value = ["table_name", "server_id"], unique = true)],
)
internal data class SyncRowEntity(
    @ColumnInfo(name = "table_name") val table: String,
    @ColumnInfo(name = "local_id") val localId: String,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "server_version") val serverVersion: Long? = null,
    @ColumnInfo(name = "object_path") val objectPath: String? = null,
) {
    /** Where this photo's object is for owner [userId]: the path the server listed, else [photoObjectPath], where this device uploads. */
    fun photoPath(userId: String) = objectPath ?: photoObjectPath(userId, serverId)
}

/**
 * A change of one local row the server has not confirmed (V10). [userId] owned the row when it
 * changed and is the only account whose session sends it (I-2). [requestId] is the sync_write
 * idempotency key. [request] stays null until the first send, then holds the request exactly as
 * sent, so every resend is the same request (SYNC-03, SYNC-04); a later change of the row becomes a
 * new item, sent after this one. [answer] is the server's conflict answer, kept for the conflict
 * screen, or for a [SyncState.REJECTED] photo the [PhotoRefusal] it got. [op] (V11) is
 * [SyncOp.UPSERT] for a write of the row as it is when sent, or [SyncOp.DELETE] for a row this
 * device deleted. A photo removed from this device is queued as an upsert and sent as a delete
 * (see [ChangeQueue]).
 */
@Entity(tableName = "sync_queue", indices = [Index("user_id"), Index(value = ["table_name", "local_id"])])
internal data class SyncQueueEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    @ColumnInfo(name = "user_id") val userId: String,
    @ColumnInfo(name = "table_name") val table: String,
    @ColumnInfo(name = "local_id") val localId: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "request_id") val requestId: String,
    val request: String? = null,
    val state: String = SyncState.WAITING.stored,
    val attempts: Int = 0,
    @ColumnInfo(name = "next_attempt_at_epoch_ms") val nextAttemptAtEpochMillis: Long = 0,
    val answer: String? = null,
    @ColumnInfo(name = "op", defaultValue = "'upsert'") val op: String = SyncOp.UPSERT.stored,
)

internal data class LocalRef(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
)

internal data class SyncStateRow(
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "table_name") val table: String,
    @ColumnInfo(name = "local_id") val localId: String,
    @ColumnInfo(name = "state") val state: String,
    /** The [PhotoRefusal] of a rejected photo; null otherwise. */
    @ColumnInfo(name = "reason") val reason: String? = null,
)

/**
 * A photo this device knows the server keeps, by local id and server id, with the size its file
 * must have and the object path its server metadata names (null: [photoObjectPath]).
 */
internal data class ServerPhotoRef(
    @ColumnInfo(name = "local_id") val localId: String,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "byte_size") val byteSize: Long,
    @ColumnInfo(name = "object_path") val objectPath: String?,
)

/** Reads rows by id whatever partition is shown: sending checks the owner itself. */
@Dao
internal interface SyncDao {
    @Query("SELECT user_id FROM plants WHERE id = :plantId")
    suspend fun plantOwner(plantId: Long): String?

    @Query("SELECT * FROM sync_rows WHERE table_name = :table AND local_id = :localId")
    suspend fun row(table: String, localId: String): SyncRowEntity?

    /** The server ids of plant [plantId]'s watering records (CF-4 order). */
    @Query(
        "SELECT * FROM sync_rows WHERE table_name = 'care_events' " +
            "AND local_id IN (SELECT id FROM watering_events WHERE plant_id = :plantId)",
    )
    suspend fun rowsOfEvents(plantId: Long): List<SyncRowEntity>

    @Insert
    suspend fun insertRow(row: SyncRowEntity)

    /**
     * The server has [version] of the row, or a later one this device already knows: a row's version
     * only rises on the server, while a resend gets the answer the server gave the request the first
     * time, which may be older than a version this device learned since.
     */
    @Query(
        "UPDATE sync_rows SET server_version = MAX(COALESCE(server_version, :version), :version) " +
            "WHERE table_name = :table AND local_id = :localId",
    )
    suspend fun confirm(table: String, localId: String, version: Long)

    @Query("DELETE FROM sync_rows WHERE table_name = :table AND local_id = :localId")
    suspend fun forgetRow(table: String, localId: String)

    @Query(
        "SELECT EXISTS(SELECT 1 FROM sync_queue WHERE table_name = :table AND local_id = :localId AND request IS NULL AND op = 'upsert')",
    )
    suspend fun hasUnsent(table: String, localId: String): Boolean

    @Query("SELECT * FROM sync_queue WHERE table_name = :table AND local_id = :localId ORDER BY seq")
    suspend fun itemsOf(table: String, localId: String): List<SyncQueueEntity>

    @Query("DELETE FROM sync_queue WHERE table_name = :table AND local_id = :localId")
    suspend fun deleteItemsOf(table: String, localId: String)

    @Query("DELETE FROM sync_queue WHERE table_name = :table AND local_id = :localId AND request IS NULL")
    suspend fun deleteUnsentOf(table: String, localId: String)

    /** Changes of plant [plantId] of the active partition that the server answered with a conflict, oldest first. */
    @Query(
        "SELECT * FROM sync_queue WHERE state = 'conflict' AND plant_id = :plantId " +
            "AND plant_id IN ($VISIBLE_PLANT_IDS) ORDER BY seq",
    )
    suspend fun conflictsOf(plantId: Long): List<SyncQueueEntity>

    @Insert
    suspend fun insert(item: SyncQueueEntity)

    /** The oldest change of every row of [userId], oldest first. A row's next change waits until the one before is confirmed. */
    @Query(
        "SELECT * FROM sync_queue WHERE seq IN " +
            "(SELECT MIN(seq) FROM sync_queue WHERE user_id = :userId GROUP BY table_name, local_id) ORDER BY seq",
    )
    suspend fun heads(userId: String): List<SyncQueueEntity>

    @Query("SELECT * FROM sync_queue WHERE seq = :seq")
    suspend fun item(seq: Long): SyncQueueEntity?

    @Query("UPDATE sync_queue SET request = :request WHERE seq = :seq AND request IS NULL")
    suspend fun freeze(seq: Long, request: String): Int

    @Query("UPDATE sync_queue SET state = 'failed', attempts = :attempts, next_attempt_at_epoch_ms = :nextAttemptAt WHERE seq = :seq")
    suspend fun failed(seq: Long, attempts: Int, nextAttemptAt: Long)

    @Query("UPDATE sync_queue SET state = 'conflict', answer = :answer WHERE seq = :seq")
    suspend fun conflict(seq: Long, answer: String)

    @Query("UPDATE sync_queue SET state = 'rejected', attempts = attempts + 1, answer = :reason WHERE seq = :seq")
    suspend fun rejected(seq: Long, reason: String)

    /** A new local change of a row whose unsent change the server refused for good gives it another try. */
    @Query(
        "UPDATE sync_queue SET state = 'waiting', answer = NULL " +
            "WHERE table_name = :table AND local_id = :localId AND request IS NULL AND state = 'rejected'",
    )
    suspend fun reopenRejected(table: String, localId: String)

    /** The user asks to try photo [photoId] again now: failed and refused changes of it go back to waiting. */
    @Query(
        "UPDATE sync_queue SET state = 'waiting', next_attempt_at_epoch_ms = 0, answer = NULL " +
            "WHERE table_name = 'growth_photos' AND local_id = :photoId AND state IN ('failed', 'rejected')",
    )
    suspend fun retryPhoto(photoId: String): Int

    @Query("DELETE FROM sync_queue WHERE seq = :seq")
    suspend fun delete(seq: Long)

    /** Rows of [userId] with a change the server has not confirmed. A deleted plant counts once: its deletion carries its records'. */
    @Query(
        "SELECT COUNT(*) FROM (SELECT DISTINCT table_name, local_id FROM sync_queue q WHERE user_id = :userId " +
            "AND NOT (op = 'delete' AND request IS NULL AND table_name <> 'plants' AND EXISTS (SELECT 1 FROM sync_queue p " +
            "WHERE p.table_name = 'plants' AND p.op = 'delete' AND p.local_id = CAST(q.plant_id AS TEXT))))",
    )
    suspend fun countRows(userId: String): Int

    @Query("SELECT MIN(next_attempt_at_epoch_ms) FROM sync_queue WHERE user_id = :userId AND state = 'failed'")
    suspend fun nextRetryAt(userId: String): Long?

    @Query(
        "SELECT plant_id, table_name, local_id, state, CASE WHEN state = 'rejected' THEN answer END AS reason FROM sync_queue",
    )
    fun observeStates(): Flow<List<SyncStateRow>>

    /** Photos whose metadata the server confirmed: their files can be fetched from the server. */
    @Query("SELECT local_id FROM sync_rows WHERE table_name = 'growth_photos' AND server_version IS NOT NULL")
    fun observeServerPhotos(): Flow<List<String>>

    @Query("SELECT * FROM plants WHERE id = :id")
    suspend fun plant(id: Long): PlantEntity?

    @Query("SELECT * FROM watering_schedules WHERE plant_id = :plantId")
    suspend fun schedule(plantId: Long): WateringScheduleEntity?

    @Query("SELECT * FROM watering_events WHERE id = :id")
    suspend fun event(id: String): WateringEventEntity?

    @Query("SELECT * FROM care_schedules WHERE plant_id = :plantId AND care_type = :careType")
    suspend fun careSchedule(plantId: Long, careType: String): CareScheduleEntity?

    @Query("SELECT * FROM care_completions WHERE id = :id")
    suspend fun careCompletion(id: String): CareCompletionEntity?

    @Query("SELECT id FROM care_completions WHERE plant_id = :plantId ORDER BY id")
    suspend fun careCompletionIdsOf(plantId: Long): List<String>

    /** The server ids of plant [plantId]'s care completions (CF-4 order). */
    @Query(
        "SELECT * FROM sync_rows WHERE table_name = 'care_completions' " +
            "AND local_id IN (SELECT id FROM care_completions WHERE plant_id = :plantId)",
    )
    suspend fun rowsOfCareCompletions(plantId: Long): List<SyncRowEntity>

    @Query("SELECT * FROM growth_records WHERE id = :id")
    suspend fun growthRecord(id: String): GrowthRecordEntity?

    @Query("SELECT id FROM watering_events WHERE plant_id = :plantId ORDER BY id")
    suspend fun eventIdsOf(plantId: Long): List<String>

    @Query("SELECT id FROM growth_records WHERE plant_id = :plantId ORDER BY id")
    suspend fun growthRecordIdsOf(plantId: Long): List<String>

    /** Whether plant [plantId] waits to be deleted on the server; its rows are gone from this device then (CF-3). */
    @Query("SELECT EXISTS(SELECT 1 FROM sync_queue WHERE table_name = 'plants' AND local_id = CAST(:plantId AS TEXT) AND op = 'delete')")
    suspend fun plantDeleteQueued(plantId: Long): Boolean

    /** Deletions of records under plant [plantId] never sent on their own: while the plant waits to be deleted, its deletion carries them. */
    @Query("SELECT * FROM sync_queue WHERE plant_id = :plantId AND table_name <> 'plants' AND op = 'delete' AND request IS NULL ORDER BY seq")
    suspend fun unsentDeletesUnder(plantId: Long): List<SyncQueueEntity>

    /** Whether a change under plant [plantId] still has to go out on its own before the plant's deletion. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sync_queue WHERE plant_id = :plantId AND table_name <> 'plants' " +
            "AND (op <> 'delete' OR request IS NOT NULL))",
    )
    suspend fun waitsUnder(plantId: Long): Boolean

    /**
     * Whether plant [plantId]'s next change to go out, a write queued before item [seq], waits to
     * go or to go again. A plant change held for the user's pick of a conflict holds nothing back
     * (CF-1), and neither do the changes behind it.
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sync_queue WHERE seq = (SELECT MIN(seq) FROM sync_queue " +
            "WHERE table_name = 'plants' AND local_id = CAST(:plantId AS TEXT)) " +
            "AND op = 'upsert' AND state IN ('waiting', 'failed') AND seq < :seq)",
    )
    suspend fun plantChangeWaitsBefore(plantId: Long, seq: Long): Boolean

    /** Whether a change of plant [plantId] or a record under it waits for the user's pick of a sync conflict. A photo's (409) is not picked on any screen. */
    @Query("SELECT EXISTS(SELECT 1 FROM sync_queue WHERE plant_id = :plantId AND state = 'conflict' AND table_name <> 'growth_photos')")
    suspend fun conflictUnder(plantId: Long): Boolean

    @Query("SELECT * FROM sync_queue WHERE plant_id = :plantId ORDER BY seq")
    suspend fun itemsUnder(plantId: Long): List<SyncQueueEntity>

    @Query("DELETE FROM sync_queue WHERE plant_id = :plantId")
    suspend fun deleteItemsUnder(plantId: Long)

    /** Puts a sent deletion back unsent, so the plant's deletion carries it again. */
    @Query("UPDATE sync_queue SET request = NULL, state = 'waiting', attempts = 0, next_attempt_at_epoch_ms = 0, answer = NULL WHERE seq = :seq")
    suspend fun unsend(seq: Long)

    /** Item [seq] goes again as a new change: [requestId], and a request made again on its next send. */
    @Query(
        "UPDATE sync_queue SET request_id = :requestId, request = NULL, state = 'waiting', attempts = 0, " +
            "next_attempt_at_epoch_ms = 0, answer = NULL WHERE seq = :seq",
    )
    suspend fun remake(seq: Long, requestId: String)

    /** Plant deletions of the active partition's account that the server answered with a conflict (the plants are gone here). */
    @Query(
        "SELECT * FROM sync_queue WHERE state = 'conflict' AND table_name = 'plants' AND op = 'delete' " +
            "AND user_id IS $ACTIVE_USER ORDER BY seq",
    )
    suspend fun deletedPlantConflicts(): List<SyncQueueEntity>

    /** Photo rows of this device's that no photo and no change stand behind any more, as after a plant deletion settles. */
    @Query(
        "DELETE FROM sync_rows WHERE table_name = 'growth_photos' AND local_id NOT IN (SELECT id FROM growth_photos) " +
            "AND local_id NOT IN (SELECT local_id FROM sync_queue WHERE table_name = 'growth_photos')",
    )
    suspend fun forgetPhotoRowsWithoutPhotos()

    @Query("SELECT * FROM growth_photos WHERE id = :id")
    suspend fun photo(id: String): GrowthPhotoEntity?

    /**
     * [userId]'s photos whose metadata the server confirmed and that wait for no change of this
     * device: their files can come from the server when this device lacks them (a new device,
     * another device's photo).
     */
    @Query(
        "SELECT growth_photos.id AS local_id, sync_rows.server_id AS server_id, growth_photos.byte_size AS byte_size, " +
            "sync_rows.object_path AS object_path " +
            "FROM growth_photos JOIN sync_rows ON sync_rows.table_name = 'growth_photos' AND sync_rows.local_id = growth_photos.id " +
            "JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE sync_rows.server_version IS NOT NULL " +
            "AND growth_records.plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND growth_photos.id NOT IN (SELECT local_id FROM sync_queue WHERE table_name = 'growth_photos') " +
            "ORDER BY growth_photos.added_at_epoch_ms, growth_photos.id",
    )
    suspend fun serverPhotos(userId: String): List<ServerPhotoRef>

    /** Photo [localId] as [serverPhotos] lists it, or null when it is no longer one of them. */
    @Query(
        "SELECT growth_photos.id AS local_id, sync_rows.server_id AS server_id, growth_photos.byte_size AS byte_size, " +
            "sync_rows.object_path AS object_path " +
            "FROM growth_photos JOIN sync_rows ON sync_rows.table_name = 'growth_photos' AND sync_rows.local_id = growth_photos.id " +
            "JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE growth_photos.id = :localId AND sync_rows.server_version IS NOT NULL " +
            "AND growth_records.plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND growth_photos.id NOT IN (SELECT local_id FROM sync_queue WHERE table_name = 'growth_photos')",
    )
    suspend fun serverPhoto(userId: String, localId: String): ServerPhotoRef?

    @Query(
        "SELECT id FROM plants WHERE user_id = :userId " +
            "AND CAST(id AS TEXT) NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'plants') ORDER BY id",
    )
    suspend fun neverQueuedPlants(userId: String): List<Long>

    @Query(
        "SELECT plant_id FROM watering_schedules WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND CAST(plant_id AS TEXT) NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'watering_schedules') " +
            "ORDER BY plant_id",
    )
    suspend fun neverQueuedSchedules(userId: String): List<Long>

    @Query(
        "SELECT id, plant_id FROM watering_events WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND id NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'care_events') " +
            "ORDER BY occurred_at_epoch_ms, id",
    )
    suspend fun neverQueuedEvents(userId: String): List<LocalRef>

    @Query(
        "SELECT plant_id FROM care_schedules WHERE care_type = :careType AND plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND CAST(plant_id AS TEXT) NOT IN (SELECT local_id FROM sync_rows WHERE table_name = :table) ORDER BY plant_id",
    )
    suspend fun neverQueuedCareSchedules(userId: String, careType: String, table: String): List<Long>

    @Query(
        "SELECT id, plant_id FROM care_completions WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND id NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'care_completions') " +
            "ORDER BY occurred_at_epoch_ms, id",
    )
    suspend fun neverQueuedCareCompletions(userId: String): List<LocalRef>

    @Query(
        "SELECT id, plant_id FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND id NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'growth_records') " +
            "ORDER BY created_at_epoch_ms, id",
    )
    suspend fun neverQueuedGrowthRecords(userId: String): List<LocalRef>

    @Query(
        "SELECT growth_photos.id AS id, growth_records.plant_id AS plant_id FROM growth_photos " +
            "JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE growth_records.plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "AND growth_photos.id NOT IN (SELECT local_id FROM sync_rows WHERE table_name = 'growth_photos') " +
            "ORDER BY growth_photos.added_at_epoch_ms, growth_photos.id",
    )
    suspend fun neverQueuedPhotos(userId: String): List<LocalRef>
}

@OptIn(ExperimentalUuidApi::class)
internal fun newUuid(): String = Uuid.random().toString()

/**
 * Queues the change of local row [localId] of [table], a row of plant [plantId], for the plant's
 * account. Call it inside the write transaction that made the change, so the change and its queue
 * item are saved together (local first). Records without an account are not queued; they go once
 * an account takes them over ([queueNeverSent]). A change of a row that already waits unsent joins
 * that item, which sends the row as it is at sending time; if the server had refused that item for
 * good ([SyncState.REJECTED]), the new change gives it another try.
 */
internal suspend fun LeafdamDatabase.queueChange(table: SyncTable, plantId: Long, localId: String) {
    val dao = syncDao()
    val owner = dao.plantOwner(plantId) ?: return
    val plantKey = plantId.toString()
    if (table != SyncTable.PLANTS && dao.row(SyncTable.PLANTS.stored, plantKey) == null) {
        queueChange(SyncTable.PLANTS, plantId, plantKey) // the server needs the plant before anything under it
    }
    if (dao.row(table.stored, localId) == null) {
        val serverId = if (table.isSchedule) checkNotNull(dao.row(SyncTable.PLANTS.stored, plantKey)).serverId else newUuid()
        dao.insertRow(SyncRowEntity(table.stored, localId, serverId))
    }
    if (!dao.hasUnsent(table.stored, localId)) {
        dao.insert(SyncQueueEntity(userId = owner, table = table.stored, localId = localId, plantId = plantId, requestId = newUuid()))
    } else {
        dao.reopenRejected(table.stored, localId)
    }
}

/**
 * Queues the deletion of local row [localId] of [table], a row of plant [plantId], which the caller
 * just deleted in its write transaction (CF-4). A change of the row not sent yet is dropped: the row
 * it would send is gone. When the server never got the row and nothing of it is on the way, the
 * row is forgotten and nothing is sent; otherwise the delete goes after what was already sent, on
 * the server version that answer brings.
 */
internal suspend fun LeafdamDatabase.queueDelete(table: SyncTable, plantId: Long, localId: String) {
    val dao = syncDao()
    val owner = dao.plantOwner(plantId) ?: return
    dao.deleteUnsentOf(table.stored, localId)
    val known = dao.row(table.stored, localId) ?: return
    if (known.serverVersion == null && dao.itemsOf(table.stored, localId).isEmpty()) {
        dao.forgetRow(table.stored, localId)
        return
    }
    dao.insert(
        SyncQueueEntity(
            userId = owner, table = table.stored, localId = localId, plantId = plantId, requestId = newUuid(), op = SyncOp.DELETE.stored,
        ),
    )
}

/**
 * Queues the deletion of plant [plantId] with its schedules, watering and care history and growth
 * records, which the caller deletes in its write transaction right after this (CF-3). Every record the
 * server has gets a deletion that is not sent on its own: the plant's deletion goes once nothing
 * else under the plant waits, and carries their server ids and versions (`children`). The server
 * refuses it when another device changed the plant or added or changed a record meanwhile, and
 * otherwise deletes the plant with everything under it (docs/sync-conflicts.md).
 */
internal suspend fun LeafdamDatabase.queuePlantDelete(plantId: Long) {
    val dao = syncDao()
    val key = plantId.toString()
    // A photo upload the server refused for good, or that lost to another device's photo on its
    // record (409), waits for the user, who can no longer act on it: it goes, so the plant's deletion
    // does not wait for it. One that loses only when it goes again is set aside then (ChangeQueue.send).
    // The server deletes the plant's photos with the plant.
    val stuck = setOf(SyncState.REJECTED.stored, SyncState.CONFLICT.stored)
    dao.itemsUnder(plantId).filter { it.table == SyncTable.PHOTOS.stored && it.state in stuck }.forEach {
        dao.delete(it.seq)
        if (dao.row(it.table, it.localId)?.serverVersion == null && dao.itemsOf(it.table, it.localId).isEmpty()) dao.forgetRow(it.table, it.localId)
    }
    if (dao.schedule(plantId) != null) queueDelete(SyncTable.SCHEDULES, plantId, key)
    dao.eventIdsOf(plantId).forEach { queueDelete(SyncTable.CARE_EVENTS, plantId, it) }
    dao.growthRecordIdsOf(plantId).forEach { queueDelete(SyncTable.GROWTH_RECORDS, plantId, it) }
    CareType.entries.forEach { if (dao.careSchedule(plantId, it.stored) != null) queueDelete(it.scheduleTable, plantId, key) }
    dao.careCompletionIdsOf(plantId).forEach { queueDelete(SyncTable.CARE_COMPLETIONS, plantId, it) }
    queueDelete(SyncTable.PLANTS, plantId, key)
}

/**
 * The deleted plant [plantId] is settled on the server (or never reached it): its server ids and
 * queue items go, and so do the server ids of its photos, which went from this device with it.
 */
internal suspend fun LeafdamDatabase.forgetDeletedPlant(plantId: Long) {
    val dao = syncDao()
    dao.itemsUnder(plantId).forEach { dao.forgetRow(it.table, it.localId) }
    dao.deleteItemsUnder(plantId)
    dao.forgetRow(SyncTable.PLANTS.stored, plantId.toString())
    dao.forgetPhotoRowsWithoutPhotos()
}

/**
 * `children` of plant [plantId]'s deletion: the server id and version of every record whose
 * deletion it carries, by table. Records this device never saw confirmed are left out; the server
 * then lists them back if it has them.
 */
internal suspend fun SyncDao.carriedChildren(plantId: Long): JsonObject {
    val rows = unsentDeletesUnder(plantId).mapNotNull { row(it.table, it.localId) }.filter { it.serverVersion != null }
    return buildJsonObject {
        rows.groupBy { it.table }.forEach { (table, ofTable) ->
            put(table, buildJsonObject { ofTable.forEach { put(it.serverId, it.serverVersion) } })
        }
    }
}

/**
 * Queues every row of [userId] that never went into the queue: records made without an account
 * that [userId] just took over (AB-1), and records saved before the queue existed (V9) or photos
 * before photos went to the server. Plants go first, so the server has each parent before its
 * children. Repeating it queues nothing new.
 */
internal suspend fun LeafdamDatabase.queueNeverSent(userId: String) {
    val dao = syncDao()
    dao.neverQueuedPlants(userId).forEach { queueChange(SyncTable.PLANTS, it, it.toString()) }
    dao.neverQueuedSchedules(userId).forEach { queueChange(SyncTable.SCHEDULES, it, it.toString()) }
    dao.neverQueuedEvents(userId).forEach { queueChange(SyncTable.CARE_EVENTS, it.plantId, it.id) }
    CareType.entries.forEach { type ->
        dao.neverQueuedCareSchedules(userId, type.stored, type.scheduleTable.stored).forEach { queueChange(type.scheduleTable, it, it.toString()) }
    }
    dao.neverQueuedCareCompletions(userId).forEach { queueChange(SyncTable.CARE_COMPLETIONS, it.plantId, it.id) }
    dao.neverQueuedGrowthRecords(userId).forEach { queueChange(SyncTable.GROWTH_RECORDS, it.plantId, it.id) }
    dao.neverQueuedPhotos(userId).forEach { queueChange(SyncTable.PHOTOS, it.plantId, it.id) }
}

/** Days since 1970-01-01 as the server's `date`. */
internal fun serverDate(epochDay: Long): String = LocalDate.fromEpochDays(epochDay).toString()

/** Epoch milliseconds as the server's `timestamptz`. */
internal fun serverTime(epochMillis: Long): String = Instant.fromEpochMilliseconds(epochMillis).toString()

/** `row_data` of rpc/sync_write for each table: the server's column names and formats (supabase/migrations). */
internal object SyncRows {
    fun plant(id: String, userId: String, plant: PlantEntity) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("name", plant.name)
        put("location", plant.location)
    }

    fun schedule(id: String, userId: String, plantId: String, schedule: WateringScheduleEntity) =
        schedule(id, userId, plantId, schedule.intervalDays, schedule.nextDueEpochDay)

    /** A watering, fertilizing or repotting schedule: the three tables have the same columns. */
    fun schedule(id: String, userId: String, plantId: String, intervalDays: Int, nextDueEpochDay: Long) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("plant_id", plantId)
        put("interval_days", intervalDays)
        put("next_due_on", serverDate(nextDueEpochDay))
    }

    fun careCompletion(id: String, userId: String, plantId: String, completion: CareCompletionEntity) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("plant_id", plantId)
        put("care_type", completion.careType)
        put("occurred_at", serverTime(completion.occurredAtEpochMillis))
        put("recorded_on", serverDate(completion.recordedEpochDay))
        put("recorded_zone_id", completion.recordedZoneId)
        put("closed_due_on", serverDate(completion.closedDueEpochDay))
        put("due_after_on", serverDate(completion.dueAfterEpochDay))
        put("canceled_at", completion.canceledAtEpochMillis?.let(::serverTime))
    }

    /**
     * A care event. [createdBy] is the request that creates it on the server (`care_events.request_id`,
     * unique per owner); a change of an existing event leaves that column as it is.
     */
    fun careEvent(id: String, userId: String, plantId: String, event: WateringEventEntity, createdBy: String?) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("plant_id", plantId)
        createdBy?.let { put("request_id", it) }
        put("kind", event.kind)
        put("occurred_at", serverTime(event.occurredAtEpochMillis))
        put("recorded_on", event.recordedEpochDay?.let(::serverDate))
        put("recorded_zone_id", event.recordedZoneId)
        put("closed_due_on", event.closedDueEpochDay?.let(::serverDate))
        put("due_after_on", event.dueAfterEpochDay?.let(::serverDate))
        put("canceled_at", event.canceledAtEpochMillis?.let(::serverTime))
        put("corrected_at", event.correctedAtEpochMillis?.let(::serverTime))
    }

    fun growthRecord(id: String, userId: String, plantId: String, record: GrowthRecordEntity) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("plant_id", plantId)
        put("record_date", serverDate(record.epochDay))
        put("memo", record.memo)
        put("client_created_at", serverTime(record.createdAtEpochMillis))
        put("client_updated_at", record.updatedAtEpochMillis?.let(::serverTime))
    }

    /** A photo whose object is already up at [objectPath]; the picker URI stays on this device. */
    fun photo(id: String, userId: String, recordId: String, photo: GrowthPhotoEntity, objectPath: String) = buildJsonObject {
        put("id", id)
        put("user_id", userId)
        put("record_id", recordId)
        put("mime_type", photo.mimeType)
        put("byte_size", photo.byteSize)
        put("client_added_at", serverTime(photo.addedAtEpochMillis))
        put("upload_state", "uploaded")
        put("object_path", objectPath)
    }
}

/** First wait after a failed send. */
const val SYNC_RETRY_FIRST_MILLIS = 10_000L

/** Longest wait between tries. */
const val SYNC_RETRY_MAX_MILLIS = 30 * 60_000L

/** How long a sync waits, when the app comes back, for the client to read its stored session again. */
internal const val SESSION_WAIT_MILLIS = 10_000L
private const val SESSION_POLL_MILLIS = 100L

/** How long to wait before try [attempt] + 1 after [attempt] tries failed: 10 s, doubling, at most 30 min. */
fun syncRetryDelayMillis(attempt: Int): Long {
    require(attempt >= 1) { "attempt counts from 1" }
    if (attempt > 20) return SYNC_RETRY_MAX_MILLIS
    return (SYNC_RETRY_FIRST_MILLIS shl (attempt - 1)).coerceAtMost(SYNC_RETRY_MAX_MILLIS)
}

/** What became of one rpc/sync_write request. */
sealed interface WriteOutcome {
    /** The server judged it: `applied` ([applied] true) or `conflict`. [answer] is the server's JSON. */
    class Answered(val applied: Boolean, val serverVersion: Long?, val answer: String) : WriteOutcome

    /** The server answered with an error (HTTP [status]); nothing was written or recorded. */
    data class Refused(val status: Int) : WriteOutcome

    /** No answer: offline, timed out, or the answer was lost. The server may or may not have written it. */
    data object Unreachable : WriteOutcome
}

/** The account server as the change queue sees it. */
interface SyncServer {
    /** The account whose session would send a request now; null when signed out. */
    fun sessionUserId(): String?

    /** Sends rpc/sync_write [request] (`table_name`, `op`, `base_version`, `row_data`) under [requestId]. */
    suspend fun write(requestId: String, request: JsonObject): WriteOutcome

    /**
     * Every row of the session's account, tombstones included, one array per table
     * (rpc/read_own_rows); null when the server gave no answer that could be read.
     */
    suspend fun readOwnRows(): JsonObject?

    /**
     * Uploads [bytes] of type [mimeType] to [path] in the private photo bucket with the session,
     * never overwriting: an object already at [path] is this photo from an earlier try.
     */
    suspend fun uploadPhoto(path: String, bytes: ByteArray, mimeType: String?): PhotoUpload

    /** Deletes the object at [path] with the session. True when it is gone, also when it was not there; false without an answer. */
    suspend fun deletePhoto(path: String): Boolean

    /** The object at [path], fetched through a link valid [PHOTO_LINK_SECONDS] that the session asked for; null when not served. */
    suspend fun downloadPhoto(path: String): ByteArray?
}

/** Reads a sync_write answer: `{"status", "server_version", "row"}`. */
fun writeOutcomeOf(answer: String): WriteOutcome {
    val json = Json.parseToJsonElement(answer).jsonObject
    val status = json["status"]?.jsonPrimitive?.content
    val version = json["server_version"]?.let { (it as? JsonPrimitive)?.longOrNull }
    return when (status) {
        "applied" -> WriteOutcome.Answered(applied = true, serverVersion = checkNotNull(version) { "applied without a version" }, answer = answer)
        "conflict" -> WriteOutcome.Answered(applied = false, serverVersion = version, answer = answer)
        else -> error("unknown sync_write status '$status'")
    }
}

/**
 * Each account's changes waiting for the server, sent with rpc/sync_write (docs/sync-push.md).
 * Screens save locally first and queue the change in the same transaction ([queueChange]); this
 * sends the queue in order, one request per row change, never with another account's session
 * (I-2). A resend repeats the first request with the same request_id, so the server never writes
 * it twice. A failed send waits [syncRetryDelayMillis], doubling each time. Answers that keep
 * another version on the server are kept as [SyncState.CONFLICT] for the user. [pull] brings the
 * server's changes the other way (docs/sync-pull.md).
 *
 * A photo's change carries its file from [photos] (docs/photo-storage.md): the file goes to its one
 * object in the private bucket first and the metadata after it, so the server never lists a photo
 * it cannot serve; a removed photo's object goes before its metadata is marked deleted. Photos go
 * after every other change, so a large upload never holds back text (P-1). [fetchPhotos] brings
 * the files of photos this device does not have.
 */
class ChangeQueue(
    private val database: LeafdamDatabase,
    private val server: SyncServer,
    private val photos: PhotoFiles,
    private val nowMillis: () -> Long,
) : UnsentChanges {
    private val dao = database.syncDao()
    private val sending = Mutex()

    private val photoUnderWay = MutableStateFlow<String?>(null)

    override val sendingPhoto: StateFlow<String?> get() = photoUnderWay

    /** What a photo's change does before its request: go on, skip to the next change, or stop this round. */
    private enum class Step { GO, NEXT, STOP }

    override suspend fun count(userId: String): Int = dao.countRows(userId)

    /** The account whose session the client holds now, if any. */
    internal fun sessionUserId(): String? = server.sessionUserId()

    /** Sends [userId]'s changes now, failed ones too, without waiting for their retry time. */
    override suspend fun send(userId: String): Int = send(userId, early = true)

    /** Photo [photoId]'s failed or refused upload goes back to waiting and is sent with the next round, at once when online. */
    override suspend fun retryPhoto(photoId: String) {
        dao.retryPhoto(photoId)
    }

    /**
     * Sends [userId]'s waiting changes in the order they were made, photos last, while [userId]'s
     * session is the client's. [early] also retries failed ones before their wait is over (app
     * entry, a new connection, the user asking); refused photos wait for the user. A record under a
     * plant waits until the server has the plant and a change of the plant queued before it went,
     * a photo until the server has the photo's record. Stops at
     * the first change that gets no answer: the rest would not get one either. Returns how many rows
     * still wait.
     */
    suspend fun send(userId: String, early: Boolean): Int = sending.withLock {
        try {
            sendRound(userId, early)
        } finally {
            photoUnderWay.value = null
        }
    }

    private suspend fun sendRound(userId: String, early: Boolean): Int {
        val tried = mutableSetOf<Long>()
        val remade = mutableSetOf<Long>()
        while (true) {
            val now = nowMillis()
            val item = dao.heads(userId).sortedBy { it.table == SyncTable.PHOTOS.stored }.firstOrNull { item ->
                item.seq !in tried && item.state != SyncState.CONFLICT.stored && item.state != SyncState.REJECTED.stored &&
                    (early || item.nextAttemptAtEpochMillis <= now) && parentOnServer(item) && goesOnItsOwn(item)
            } ?: break
            tried += item.seq
            if (server.sessionUserId() != userId) break
            photoUnderWay.value = item.localId.takeIf { item.table == SyncTable.PHOTOS.stored }
            if (item.table == SyncTable.PHOTOS.stored) {
                when (photoStep(item)) {
                    Step.GO -> Unit
                    Step.NEXT -> continue
                    Step.STOP -> break
                }
            }
            val request = frozenRequest(item) ?: continue
            val deletes = request["op"]?.jsonPrimitive?.content == SyncOp.DELETE.stored
            when (val outcome = server.write(item.requestId, request)) {
                is WriteOutcome.Answered -> when {
                    outcome.applied -> settled(item, deletes, checkNotNull(outcome.serverVersion))
                    // Nothing to choose: the server already has what this change asked for (SYNC-05).
                    outcome.serverVersion != null && alreadyOnServer(request, outcome.answer) -> settled(item, deletes, outcome.serverVersion)
                    setAside(item) -> Unit
                    // Remade (once a round): it goes again at once as a new request.
                    item.seq !in remade && refusedBeforeThePlantCameBack(item, outcome.answer) -> {
                        remade += item.seq
                        tried -= item.seq
                    }
                    else -> heldForThePick(item, outcome)
                }
                is WriteOutcome.Refused -> when {
                    // The session itself was refused (ended elsewhere, account deleted): no later change would go either.
                    outcome.status == 401 -> {
                        failed(item)
                        break
                    }
                    // 409 for a photo: the record already has another live photo on the server, put there by another device.
                    item.table != SyncTable.PHOTOS.stored || outcome.status != 409 -> failed(item)
                    setAside(item) -> Unit
                    else -> dao.conflict(item.seq, """{"status":"conflict","row":null}""")
                }
                WriteOutcome.Unreachable -> {
                    failed(item)
                    break
                }
            }
        }
        return dao.countRows(userId)
    }

    /**
     * [item] is on the server at [version]: the row is confirmed there, or forgotten once its request
     * [deletes] it there (a deletion, or a photo removed from this device; a plant with everything under it).
     */
    private suspend fun settled(item: SyncQueueEntity, deletes: Boolean, version: Long) = database.write {
        dao.delete(item.seq)
        when {
            !deletes -> dao.confirm(item.table, item.localId, version)
            item.table == SyncTable.PLANTS.stored -> database.forgetDeletedPlant(item.plantId)
            else -> dao.forgetRow(item.table, item.localId)
        }
    }

    /**
     * [item] waits for the user's pick with the server's conflict [answer] (CF-1, CF-2). A row this
     * device never saw confirmed that the answer shows live on the server, as a restored row the
     * server has with other values (docs/export-format.md), is known there at the answer's version
     * from now on: what hangs under it goes out without waiting for the pick.
     */
    private suspend fun heldForThePick(item: SyncQueueEntity, answer: WriteOutcome.Answered) = database.write {
        dao.conflict(item.seq, answer.answer)
        val json = Json.parseToJsonElement(answer.answer).jsonObject
        val live = (json["row"] as? JsonObject)?.isTombstone() == false && (json["plant"] as? JsonObject)?.isTombstone() != true
        if (live && answer.serverVersion != null && dao.row(item.table, item.localId)?.serverVersion == null) {
            dao.confirm(item.table, item.localId, answer.serverVersion)
        }
    }

    /**
     * CF-3. Whether [item]'s conflict [answer] refused it because its plant was deleted, at a plant
     * version older than the one this device knows now. The plant came back after that answer, by
     * this device's pick or another device's that a pull brought, and a resend gets the answer again
     * because the server keeps one answer per request_id (the first answer was lost). Nothing was
     * written for it, so it is remade as a new change: a new request_id, its request made from the
     * row as it is now on the version this device knows for the row. A refusal at the plant version
     * this device knows, or a newer one, is a deletion the user has to see.
     */
    private suspend fun refusedBeforeThePlantCameBack(item: SyncQueueEntity, answer: String): Boolean {
        val refusedAt = deletedPlantVersionOf(answer) ?: return false
        return database.write {
            val known = dao.row(SyncTable.PLANTS.stored, item.plantId.toString())?.serverVersion
            if (known == null || refusedAt >= known || dao.item(item.seq)?.requestId != item.requestId) return@write false
            dao.remake(item.seq, newUuid())
            true
        }
    }

    /**
     * A deletion a plant's deletion carries is not sent on its own, and the plant's deletion waits
     * until nothing else under the plant does, so its `children` are final (CF-3).
     */
    private suspend fun goesOnItsOwn(item: SyncQueueEntity): Boolean = when {
        item.op != SyncOp.DELETE.stored -> true
        item.table == SyncTable.PLANTS.stored -> !dao.waitsUnder(item.plantId)
        else -> item.request != null || !dao.plantDeleteQueued(item.plantId)
    }

    /**
     * A change sent before the user deleted its plant here met another device's change: another
     * version of the row, or for a photo another device's photo on its record (409). It is not
     * shown as a conflict of a record that is gone: a sent deletion goes back to being carried, any
     * other change is dropped, and the known version stays as it was. The plant's deletion then
     * goes; when it carries an old version the server refuses it and the user is asked about the plant.
     */
    private suspend fun setAside(item: SyncQueueEntity): Boolean {
        if (item.table == SyncTable.PLANTS.stored && item.op == SyncOp.DELETE.stored) return false
        return database.write {
            if (!dao.plantDeleteQueued(item.plantId)) return@write false
            if (item.op == SyncOp.DELETE.stored) dao.unsend(item.seq) else dao.delete(item.seq)
            true
        }
    }

    /** When the first failed change of [userId] may be tried again, or null if none failed. */
    suspend fun nextRetryAt(userId: String): Long? = dao.nextRetryAt(userId)

    /**
     * Brings the rows of [userId] the server changed since this device last saw them, by
     * `server_version`, into [userId]'s partition (docs/sync-pull.md): a new device gets the
     * account's records, another device's changes and deletions come in, and nothing this device
     * has not sent yet is overwritten. Reads only with [userId]'s own session and writes only rows
     * of [userId], whichever partition is shown (I-1, I-2). Waits for a send under way, so the two
     * never interleave. Returns null when the server was not read (another session, no answer).
     */
    suspend fun pull(userId: String): PullResult? = sending.withLock {
        if (server.sessionUserId() != userId) return@withLock null
        val answer = server.readOwnRows() ?: return@withLock null
        database.applyServerRows(userId, serverSnapshotOf(answer))
    }

    /**
     * Fetches the files of [userId]'s photos that the server keeps and this device lacks (a new
     * device, another device's photo), each through a link valid [PHOTO_LINK_SECONDS] that only
     * [userId]'s session can get (docs/photo-storage.md). A file is kept only whole, with the size
     * its metadata gives, and only if a pull did not take the photo off meanwhile; sending waits
     * just for that check, not for the download. Returns how many came in; the rest are tried on
     * the next pull. Nothing is fetched for another account's session.
     */
    suspend fun fetchPhotos(userId: String): Int {
        var fetched = 0
        for (wanted in dao.serverPhotos(userId)) {
            if (photos.has(wanted.localId)) continue
            if (server.sessionUserId() != userId) break
            val bytes = server.downloadPhoto(wanted.objectPath ?: photoObjectPath(userId, wanted.serverId)) ?: continue
            if (bytes.size.toLong() != wanted.byteSize) continue
            val stored = sending.withLock {
                server.sessionUserId() == userId && dao.serverPhoto(userId, wanted.localId) == wanted && photos.store(wanted.localId, bytes)
            }
            if (stored) fetched++
        }
        return fetched
    }

    /**
     * Keeps [userId]'s changes going out while collected, with no live subscription (SV-3): all of
     * them at once first (the app came to the screen or got a connection), then [afterFirstSend],
     * then each change as it is saved, and failed ones when their wait is over. Cancel it when the
     * account signs out or the connection drops.
     */
    suspend fun keepSending(userId: String, afterFirstSend: suspend () -> Unit = {}): Unit = coroutineScope {
        val changed = Channel<Unit>(Channel.CONFLATED)
        // Watching starts before the first send, and its first signal comes once it watches, so a
        // change saved while this starts is never missed.
        launch { database.invalidationTracker.createFlow("sync_queue").collect { changed.trySend(Unit) } }
        send(userId, early = true)
        afterFirstSend()
        while (true) {
            val wait = nextRetryAt(userId)?.let { (it - nowMillis()).coerceAtLeast(0) }
            if (wait == null) changed.receive() else withTimeoutOrNull(wait) { changed.receive() }
            send(userId, early = false)
        }
    }

    private suspend fun failed(item: SyncQueueEntity) {
        val attempts = item.attempts + 1
        dao.failed(item.seq, attempts, nowMillis() + syncRetryDelayMillis(attempts))
    }

    /**
     * Whether the server has what [item] hangs under: the plant, and for a photo still on this device
     * its record. A record also waits for a change of its plant queued before it, so a plant brought
     * back (CF-3) is back on the server before anything under it goes, also when its send failed.
     */
    private suspend fun parentOnServer(item: SyncQueueEntity): Boolean {
        if (item.table == SyncTable.PLANTS.stored) return true
        if (dao.row(SyncTable.PLANTS.stored, item.plantId.toString())?.serverVersion == null) return false
        if (dao.plantChangeWaitsBefore(item.plantId, item.seq)) return false
        if (item.table != SyncTable.PHOTOS.stored) return true
        val recordId = dao.photo(item.localId)?.recordId ?: return true
        return dao.row(SyncTable.GROWTH_RECORDS.stored, recordId)?.serverVersion != null
    }

    /**
     * Puts photo [item]'s object where its request needs it. A photo still on this device is
     * uploaded before its metadata is first sent (a frozen request was uploaded before it froze);
     * an upload refused for good ([PhotoRefusal]) or a missing file stops the photo until the user
     * asks again. A removed photo's object is deleted before its metadata is marked deleted, and a
     * photo the server never listed needs nothing more.
     */
    private suspend fun photoStep(item: SyncQueueEntity): Step {
        val current = dao.item(item.seq) ?: return Step.NEXT
        val frozenOp = current.request?.let { Json.parseToJsonElement(it).jsonObject["op"]?.jsonPrimitive?.content }
        val known = checkNotNull(dao.row(current.table, current.localId))
        val path = known.photoPath(current.userId)
        val photo = dao.photo(current.localId)
        if (frozenOp == "upsert" || (frozenOp == null && photo != null)) {
            if (frozenOp != null || photo == null || dao.plantOwner(current.plantId) != current.userId) return Step.GO
            val bytes = photos.read(photo.id) ?: return rejected(current, PhotoRefusal.FILE_MISSING)
            return when (val upload = server.uploadPhoto(path, bytes, photo.mimeType)) {
                PhotoUpload.Stored -> Step.GO
                is PhotoUpload.Refused -> rejected(current, upload.reason)
                PhotoUpload.Failed -> {
                    failed(current)
                    Step.STOP
                }
            }
        }
        if (!server.deletePhoto(path)) {
            failed(current)
            return Step.STOP
        }
        if (frozenOp == null && known.serverVersion == null) {
            database.write {
                dao.delete(current.seq)
                dao.forgetRow(current.table, current.localId)
            }
            return Step.NEXT
        }
        return Step.GO
    }

    private suspend fun rejected(item: SyncQueueEntity, reason: PhotoRefusal): Step {
        dao.rejected(item.seq, reason.stored)
        return Step.NEXT
    }

    /**
     * The request [item] sends: the one sent before, or, on its first send, the row as it is now
     * (or its deletion) with the server version this device last saw, saved before it leaves. A
     * photo removed from this device is a deletion too. Null (and the item is dropped) when the row
     * is gone or no longer [item]'s account's, or when a deleted row never reached the server.
     */
    private suspend fun frozenRequest(item: SyncQueueEntity): JsonObject? = database.write {
        val current = dao.item(item.seq) ?: return@write null
        current.request?.let { return@write Json.parseToJsonElement(it).jsonObject }
        val known = checkNotNull(dao.row(current.table, current.localId))
        val deletes = current.op == SyncOp.DELETE.stored ||
            (current.table == SyncTable.PHOTOS.stored && dao.photo(current.localId) == null)
        val rowData = if (deletes) {
            known.serverVersion?.let { buildJsonObject { put("id", known.serverId); put("user_id", current.userId) } }
        } else {
            rowData(current, known)
        }
        if (rowData == null) {
            dao.delete(current.seq)
            if (deletes && current.table == SyncTable.PLANTS.stored) {
                database.forgetDeletedPlant(current.plantId)
            } else if (deletes && dao.itemsOf(current.table, current.localId).isEmpty()) {
                dao.forgetRow(current.table, current.localId)
            }
            return@write null
        }
        val request = buildJsonObject {
            put("table_name", current.table)
            put("op", if (deletes) SyncOp.DELETE.stored else SyncOp.UPSERT.stored)
            put("base_version", known.serverVersion)
            put("row_data", rowData)
            if (deletes && current.table == SyncTable.PLANTS.stored) put("children", dao.carriedChildren(current.plantId))
        }
        check(dao.freeze(current.seq, request.toString()) == 1)
        request
    }

    private suspend fun rowData(item: SyncQueueEntity, known: SyncRowEntity): JsonObject? {
        if (dao.plantOwner(item.plantId) != item.userId) return null
        val plantId = checkNotNull(dao.row(SyncTable.PLANTS.stored, item.plantId.toString())).serverId
        return when (item.table) {
            SyncTable.PLANTS.stored -> dao.plant(item.plantId)?.let { SyncRows.plant(known.serverId, item.userId, it) }
            SyncTable.SCHEDULES.stored -> dao.schedule(item.plantId)?.let { SyncRows.schedule(known.serverId, item.userId, plantId, it) }
            SyncTable.CARE_EVENTS.stored -> dao.event(item.localId)?.takeIf { it.plantId == item.plantId }?.let {
                SyncRows.careEvent(known.serverId, item.userId, plantId, it, createdBy = item.requestId.takeIf { known.serverVersion == null })
            }
            SyncTable.GROWTH_RECORDS.stored -> dao.growthRecord(item.localId)?.takeIf { it.plantId == item.plantId }?.let {
                SyncRows.growthRecord(known.serverId, item.userId, plantId, it)
            }
            SyncTable.PHOTOS.stored -> dao.photo(item.localId)?.takeIf { dao.growthRecord(it.recordId)?.plantId == item.plantId }?.let {
                val record = dao.row(SyncTable.GROWTH_RECORDS.stored, it.recordId) ?: return null
                SyncRows.photo(known.serverId, item.userId, record.serverId, it, known.photoPath(item.userId))
            }
            SyncTable.FERTILIZING_SCHEDULES.stored, SyncTable.REPOTTING_SCHEDULES.stored -> {
                val type = checkNotNull(SyncTable.entries.single { it.stored == item.table }.careType)
                dao.careSchedule(item.plantId, type.stored)?.let { SyncRows.schedule(known.serverId, item.userId, plantId, it.intervalDays, it.nextDueEpochDay) }
            }
            SyncTable.CARE_COMPLETIONS.stored -> dao.careCompletion(item.localId)?.takeIf { it.plantId == item.plantId }?.let {
                SyncRows.careCompletion(known.serverId, item.userId, plantId, it)
            }
            else -> null
        }
    }
}

/**
 * Keeps the signed-in account in step with the server for as long as it is collected and the
 * device has a connection ([online]), with no live subscription (SV-3). Each time that starts (the
 * app came to the screen, a new connection, a sign-in), everything waiting goes out first, then the
 * server's changes come in once ([ChangeQueue.pull], handed to [onPulled]), then the files of
 * photos this device lacks ([ChangeQueue.fetchPhotos], [onPhotosFetched] when any came); after
 * that each change goes out as it is saved. Nothing runs while signed out, waiting to sign in
 * again, or offline.
 */
suspend fun syncWhileOnline(
    queue: ChangeQueue,
    accounts: StateFlow<AccountState>,
    online: Flow<Boolean>,
    onPulled: suspend (PullResult) -> Unit = {},
    onPhotosFetched: suspend () -> Unit = {},
) {
    combine(accounts, online) { state, connected ->
        (state as? AccountState.SignedIn)?.takeIf { connected && !it.offline && it.userId.isNotBlank() }?.userId
    }.distinctUntilChanged().collectLatest { userId ->
        if (userId == null) return@collectLatest
        // supabase-kt drops the client's session when the app leaves the screen and reads it back from
        // storage when it returns, while Accounts keeps showing the account. Reading or sending before
        // that would find no session and wait for the next entry, so wait for it here (bounded).
        // ponytail: a session flow from Accounts would replace this poll.
        withTimeoutOrNull(SESSION_WAIT_MILLIS) {
            while (queue.sessionUserId() != userId) delay(SESSION_POLL_MILLIS)
        }
        try {
            coroutineScope {
                // Photo files come down beside sending, once the server was read: a new change goes out
                // between two photos rather than after all of them.
                val pulled = CompletableDeferred<Unit>()
                launch {
                    pulled.await()
                    try {
                        if (queue.fetchPhotos(userId) > 0) onPhotosFetched()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The next entry, connection or sign-in fetches again.
                    }
                }
                queue.keepSending(userId) {
                    try {
                        queue.pull(userId)?.let { onPulled(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Sending goes on; the next entry, connection or sign-in reads the server again.
                    }
                    pulled.complete(Unit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A broken local row must not stop the app; the next entry or connection tries again.
        }
    }
}

/**
 * What waits to be sent, per local row of any partition; screens look up only their own rows. A
 * photo's upload is shown apart ([photo]) and never counts toward its record or plant (P-1, P-4).
 */
class SyncStatuses internal constructor(rows: List<SyncStateRow>, private val photosOnServer: Set<String> = emptySet()) {
    private val records = rows.filter { it.table != SyncTable.PHOTOS.stored }
    private val byRow = records.groupBy({ it.table to it.localId }, { stateOf(it.state) }).mapValues { (_, states) -> states.worst() }
    private val byPlant = records.groupBy({ it.plantId }, { stateOf(it.state) }).mapValues { (_, states) -> states.worst() }
    private val byPhoto = rows.filter { it.table == SyncTable.PHOTOS.stored }.groupBy { it.localId }.mapValues { (_, items) ->
        val worst = items.maxBy { stateOf(it.state).ordinal }
        PhotoSyncStatus(stateOf(worst.state), PhotoRefusal.of(worst.reason))
    }
    private val stuckByPlant = rows.filter {
        val state = stateOf(it.state)
        state == SyncState.REJECTED || (state == SyncState.CONFLICT && it.table == SyncTable.PHOTOS.stored)
    }.groupBy({ it.plantId }, { it.table to it.localId }).mapValues { (_, stuck) -> stuck.toSet() }

    fun plant(id: Long): SyncState? = byRow[SyncTable.PLANTS.stored to id.toString()]

    fun schedule(plantId: Long): SyncState? = byRow[SyncTable.SCHEDULES.stored to plantId.toString()]

    fun event(id: String): SyncState? = byRow[SyncTable.CARE_EVENTS.stored to id]

    fun growthRecord(id: String): SyncState? = byRow[SyncTable.GROWTH_RECORDS.stored to id]

    fun careSchedule(plantId: Long, type: CareType): SyncState? = byRow[type.scheduleTable.stored to plantId.toString()]

    fun careCompletion(id: String): SyncState? = byRow[SyncTable.CARE_COMPLETIONS.stored to id]

    /** The furthest-from-sent state of plant [plantId] and every record under it, photos aside. */
    fun anyOfPlant(plantId: Long): SyncState? = byPlant[plantId]

    /** Where photo [id]'s upload or removal stands; null when nothing of it waits. */
    fun photo(id: String): PhotoSyncStatus? = byPhoto[id]

    /** How many records and photos of plant [plantId] the server did not take and that nothing sends again by itself. */
    fun stuckOfPlant(plantId: Long): Int = stuckByPlant[plantId]?.size ?: 0

    /** The tables [stuckOfPlant] counts them in. */
    internal fun stuckTablesOfPlant(plantId: Long): Set<SyncTable> {
        val tables = stuckByPlant[plantId].orEmpty().map { (table, _) -> table }
        return SyncTable.entries.filterTo(mutableSetOf()) { it.stored in tables }
    }

    /** Whether the server keeps photo [id] with nothing of it waiting: its file can come from the server. */
    fun photoOnServer(id: String): Boolean = id in photosOnServer && id !in byPhoto

    companion object {
        val None = SyncStatuses(emptyList())

        private fun stateOf(stored: String) = SyncState.entries.first { it.stored == stored }

        private fun List<SyncState>.worst(): SyncState = maxBy { it.ordinal }
    }
}

/** [SyncStatuses] now and after every queue change. */
fun LeafdamDatabase.syncStatuses(): Flow<SyncStatuses> =
    combine(syncDao().observeStates(), syncDao().observeServerPhotos()) { rows, photos -> SyncStatuses(rows, photos.toSet()) }
