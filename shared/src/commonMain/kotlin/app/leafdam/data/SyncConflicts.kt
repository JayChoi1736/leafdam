package app.leafdam.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** What the conflict screen compares of one record (CF-1): the values the user sees, never single fields. */
sealed interface RecordValues {
    data class PlantValues(val name: String, val location: String?) : RecordValues

    data class ScheduleValues(val intervalDays: Int, val nextDueEpochDay: Long) : RecordValues

    data class EventValues(val event: WateringEvent) : RecordValues

    /** A growth note without its photo: a photo's upload has its own state (docs/photo-storage.md). */
    data class GrowthValues(val epochDay: Long, val memo: String) : RecordValues

    data class CareScheduleValues(val type: CareType, val intervalDays: Int, val nextDueEpochDay: Long) : RecordValues

    data class CareCompletionValues(val completion: CareCompletion) : RecordValues
}

/**
 * A record of plant [plantId] that this device changed while another device changed it too, and the
 * other change reached the server first (CF-1, SYNC-06). Only this device, the one that synced
 * later, has it. Until the user picks, this device keeps and shows [mine] marked 충돌; [theirs] is
 * the server's value it was judged against.
 */
class EditConflict internal constructor(
    internal val seq: Long,
    internal val table: SyncTable,
    internal val localId: String,
    val plantId: Long,
    val mine: RecordValues,
    val theirs: RecordValues,
    internal val serverVersion: Long,
    internal val answer: String,
    internal val serverValues: Any,
)

enum class ConflictChoice {
    /** Keep this device's value: it is sent again on the server's version and reaches the other devices. */
    MINE,

    /** Take the other device's value: this device's change is dropped and nothing is sent. */
    THEIRS,
}

/**
 * Edit conflicts of the active partition and the user's pick (docs/sync-conflicts.md). Nothing is
 * merged: a pick takes one whole record, also when the two devices changed different fields of it.
 * Conflicts with a deletion (CF-2, CF-3) are [DeleteConflicts].
 */
class SyncConflicts(private val database: LeafdamDatabase) {
    private val dao = database.syncDao()
    private val pull = database.pullDao()

    /** The edit conflicts of plant [plantId], oldest first; none for a plant of another partition. */
    suspend fun forPlant(plantId: Long): List<EditConflict> = dao.conflictsOf(plantId).mapNotNull { editConflictOf(it) }

    /**
     * Applies [choice] to [conflict] in one transaction. [ConflictChoice.THEIRS] writes the server's
     * values here and drops this device's waiting changes of the record. [ConflictChoice.MINE] queues
     * the record as this device has it, with a new request, on the server's version, so it goes out
     * as an ordinary change (and meets a newer version as a new conflict). Either way the record
     * stops showing 충돌. Returns false, changing nothing, when the conflict is gone or no longer
     * the one shown (another pick, a sign-out, a newer answer).
     */
    suspend fun resolve(conflict: EditConflict, choice: ConflictChoice): Boolean = database.write {
        val item = dao.item(conflict.seq)
        if (item == null || item.state != SyncState.CONFLICT.stored || item.answer != conflict.answer) return@write false
        if (database.plantDao().getById(conflict.plantId) == null) return@write false
        if (choice == ConflictChoice.THEIRS) {
            when (val values = conflict.serverValues) {
                is PlantEntity -> pull.updatePlant(conflict.plantId, values.name, values.location)
                is WateringScheduleEntity -> pull.upsertSchedule(values.copy(plantId = conflict.plantId))
                is WateringEventEntity -> pull.upsertEvent(values.copy(id = conflict.localId, plantId = conflict.plantId))
                is GrowthRecordEntity -> pull.upsertGrowthRecord(values.copy(id = conflict.localId, plantId = conflict.plantId))
                is CareScheduleEntity -> pull.upsertCareSchedule(values.copy(plantId = conflict.plantId))
                is CareCompletionEntity -> pull.upsertCareCompletion(values.copy(id = conflict.localId, plantId = conflict.plantId))
                else -> error("unexpected values of ${conflict.table}")
            }
        }
        dao.confirm(conflict.table.stored, conflict.localId, conflict.serverVersion)
        dao.deleteItemsOf(conflict.table.stored, conflict.localId)
        if (choice == ConflictChoice.MINE) database.queueChange(conflict.table, conflict.plantId, conflict.localId)
        true
    }

    /** [item] as an edit conflict, or null when it is not one: a deletion, or the server has no live row. */
    private suspend fun editConflictOf(item: SyncQueueEntity): EditConflict? {
        if (item.op != SyncOp.UPSERT.stored) return null
        val table = SyncTable.entries.firstOrNull { it.stored == item.table } ?: return null
        val answer = item.answer ?: return null
        val json = Json.parseToJsonElement(answer).jsonObject
        val row = json["row"] as? JsonObject ?: return null
        if (row.isTombstone() || (json["plant"] as? JsonObject)?.isTombstone() == true) return null
        val theirs = try {
            rowValues(table, row)
        } catch (e: Exception) {
            return null // an answer this version cannot read stays a plain 충돌 line
        }
        val mine: Any = localValuesOf(dao, table, item) ?: return null
        return EditConflict(
            seq = item.seq,
            table = table,
            localId = item.localId,
            plantId = item.plantId,
            mine = recordValuesOf(mine, item),
            theirs = recordValuesOf(theirs, item),
            serverVersion = json.getValue("server_version").jsonPrimitive.long,
            answer = answer,
            serverValues = theirs,
        )
    }
}

/**
 * The record [item] changes as this device has it now, in the shape [rowValues] reads the server's;
 * null when it is gone here, and for a photo, whose upload has its own line and no pick
 * (docs/photo-storage.md).
 */
internal suspend fun localValuesOf(dao: SyncDao, table: SyncTable, item: SyncQueueEntity): Any? = when (table) {
    SyncTable.PLANTS -> dao.plant(item.plantId)
    SyncTable.SCHEDULES -> dao.schedule(item.plantId)
    SyncTable.CARE_EVENTS -> dao.event(item.localId)
    SyncTable.GROWTH_RECORDS -> dao.growthRecord(item.localId)
    SyncTable.PHOTOS -> null
    SyncTable.FERTILIZING_SCHEDULES, SyncTable.REPOTTING_SCHEDULES -> dao.careSchedule(item.plantId, checkNotNull(table.careType).stored)
    SyncTable.CARE_COMPLETIONS -> dao.careCompletion(item.localId)
}

/** [values], a local or server row of [item]'s record, as the conflict screens show it. */
internal fun recordValuesOf(values: Any, item: SyncQueueEntity): RecordValues = when (values) {
    is PlantEntity -> RecordValues.PlantValues(values.name, values.location)
    is WateringScheduleEntity -> RecordValues.ScheduleValues(values.intervalDays, values.nextDueEpochDay)
    is WateringEventEntity -> RecordValues.EventValues(values.copy(id = item.localId, plantId = item.plantId).toEvent())
    is GrowthRecordEntity -> RecordValues.GrowthValues(values.epochDay, values.memo)
    is CareScheduleEntity -> RecordValues.CareScheduleValues(CareType.fromStored(values.careType), values.intervalDays, values.nextDueEpochDay)
    is CareCompletionEntity -> RecordValues.CareCompletionValues(values.copy(id = item.localId, plantId = item.plantId).toCompletion())
    else -> error("unexpected values of ${item.table}")
}
