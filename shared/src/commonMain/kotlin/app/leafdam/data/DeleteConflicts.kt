package app.leafdam.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/** What a conflict with a deletion is about (CF-2, CF-3; docs/sync-conflicts.md). */
enum class DeleteConflictKind {
    /** This device changed a record that another device deleted first (SYNC-07). */
    CHANGED_DELETED_RECORD,

    /** This device deleted a record that another device changed first (SYNC-08). */
    DELETED_CHANGED_RECORD,

    /** This device recorded something under a plant, or changed the plant, that another device deleted first (SYNC-09). */
    CHANGED_DELETED_PLANT,

    /** This device deleted a plant that another device changed, or added to or changed a record of, first. */
    DELETED_CHANGED_PLANT,
}

/** The user's pick for a [DeleteConflict]; either way every device and the server end up the same. */
enum class DeleteChoice {
    /** It ends up deleted: 삭제 유지, 그래도 삭제. */
    DELETE,

    /** It ends up kept, with the same ids: 되살리기, 삭제 취소. */
    KEEP,
}

/**
 * A deletion that met another device's change on the server. Only the device that synced later
 * has it; until the user picks, the deletion waits and nothing of either side is lost.
 * [plantName] is the plant's name as this device has it, or, for a plant this device deleted, as
 * the server has it. [values] is this device's changed record ([DeleteConflictKind.CHANGED_DELETED_RECORD])
 * or the other device's ([DeleteConflictKind.DELETED_CHANGED_RECORD]); null for the plant kinds.
 * [records] counts, for [DeleteConflictKind.CHANGED_DELETED_PLANT], this device's records waiting
 * under the plant, and for [DeleteConflictKind.DELETED_CHANGED_PLANT] the records the server has.
 */
class DeleteConflict internal constructor(
    val kind: DeleteConflictKind,
    val plantId: Long,
    val plantName: String,
    val values: RecordValues?,
    val records: Int,
    internal val items: List<SyncQueueEntity>,
)

/** The parts of a sync_write conflict answer a deletion conflict needs. */
private class Answer(json: JsonObject) {
    val row = json["row"] as? JsonObject
    val plant = json["plant"] as? JsonObject
    val children = json["children"] as? JsonObject
}

private fun answerOf(text: String) = Answer(Json.parseToJsonElement(text).jsonObject)

private fun JsonObject.version(): Long = getValue("server_version").jsonPrimitive.long

/**
 * Which deletion conflict the server's conflict [answer] to a change of [table] ([op]) is, or null
 * when it is none (an edit conflict, CF-1) or cannot be read. A change under a plant the server
 * deleted is about the plant, whatever the record (CF-3).
 */
internal fun deleteConflictKind(table: String, op: String, answer: String): DeleteConflictKind? = try {
    val read = answerOf(answer)
    val row = read.row
    val delete = op == SyncOp.DELETE.stored
    when {
        read.plant?.isTombstone() == true -> DeleteConflictKind.CHANGED_DELETED_PLANT
        row == null -> null
        table == SyncTable.PLANTS.stored && delete -> DeleteConflictKind.DELETED_CHANGED_PLANT.takeIf { !row.isTombstone() }
        table == SyncTable.PLANTS.stored -> DeleteConflictKind.CHANGED_DELETED_PLANT.takeIf { row.isTombstone() }
        delete -> DeleteConflictKind.DELETED_CHANGED_RECORD.takeIf { !row.isTombstone() }
        else -> DeleteConflictKind.CHANGED_DELETED_RECORD.takeIf { row.isTombstone() }
    }
} catch (e: Exception) {
    null // an answer this version cannot read stays a plain 충돌 line
}

/**
 * The version of the deleted plant that a conflict [answer] names (`plant`, a tombstone): the
 * answer refused a change under the plant because the plant was deleted. Null for any other answer.
 */
internal fun deletedPlantVersionOf(answer: String): Long? = try {
    answerOf(answer).plant?.takeIf { it.isTombstone() }?.version()
} catch (e: Exception) {
    null
}

/**
 * CF-3, the one place that settles what this device knows of the rows 식물 되살리기 brought back.
 * The plant's return brings back what was deleted together with it, and its answer lists those rows
 * with their versions (`revived`). Every write raises a row's version by one, so the deletion and
 * the return together raise it by two: a row that comes back at exactly two above the version
 * this device's own state of it stands on was written by nobody else meanwhile. That version is
 *
 * - for a request already sent whose answer this device has not read (it is kept and sent again
 *   as it was, SYNC-03), the version the request was made on;
 * - for a change waiting for the user's pick of an edit conflict, the version the server answered with;
 * - otherwise the version this device knows (a change not sent yet goes on it, or nothing waits).
 *
 * Such a row takes the new version, so this device's waiting change goes on it as this device's
 * record and is no edit conflict, and so does a change made after the return. A kept request on
 * it was never written (it would have added a write), so it is made again as a new change on the
 * new version, from the row as it is now. Any other row was written by someone else in between,
 * or by the kept request itself, whose answer was lost: a kept request is sent again as it was and
 * its answer decides ([ChangeQueue] settles a written one on the return's version when that
 * accounts for it), and a row with no kept request keeps the version this device knows, so a change
 * of it meets the other device's as an edit conflict (CF-1) and the pull brings the other device's
 * change to a row with nothing waiting. Rows this device does not know are left to the pull.
 */
internal suspend fun LeafdamDatabase.reconcileRevived(answer: String) {
    val revived = Json.parseToJsonElement(answer).jsonObject["revived"] as? JsonObject ?: return
    val sync = syncDao()
    for ((table, rows) in revived) {
        for (row in rows.jsonArray.map { it.jsonObject }) {
            val local = pullDao().localIdOf(table, row.getValue("id").jsonPrimitive.content) ?: continue
            val back = row.version()
            val head = sync.itemsOf(table, local).firstOrNull()
            val kept = head?.takeIf { it.request != null && it.state in setOf(SyncState.WAITING.stored, SyncState.FAILED.stored) }
            val standsOn = when {
                kept != null -> versionIn(checkNotNull(kept.request), "base_version")
                head?.state == SyncState.CONFLICT.stored -> head.answer?.let { versionIn(it, "server_version") }
                else -> sync.row(table, local)?.serverVersion
            }
            when {
                standsOn != null && back == standsOn + 2 -> {
                    sync.confirm(table, local, back)
                    if (kept != null) sync.remake(kept.seq, newUuid())
                }
                kept != null -> sync.revivedAt(kept.seq, back)
            }
        }
    }
}

private fun versionIn(json: String, key: String): Long? = try {
    (Json.parseToJsonElement(json).jsonObject[key] as? JsonPrimitive)?.longOrNull
} catch (e: Exception) {
    null
}

/**
 * Deletion conflicts of the active partition and the user's pick (CF-2, CF-3; docs/sync-conflicts.md).
 * Each pick is one transaction; what has to reach the other devices goes into the change queue.
 */
class DeleteConflicts(private val database: LeafdamDatabase) {
    private val dao = database.syncDao()
    private val pull = database.pullDao()

    /**
     * The deletion conflicts of plant [plantId]: its records' first, oldest first, then the plant's
     * (every change under it the server refused because another device deleted the plant, as one).
     * For a plant this device deleted and another device changed, the one conflict of that deletion.
     * None for a plant of another partition.
     */
    suspend fun forPlant(plantId: Long): List<DeleteConflict> {
        val plant = dao.plant(plantId)
        if (plant == null) return deletedPlants().filter { it.plantId == plantId }
        val items = dao.conflictsOf(plantId)
        val records = items.mapNotNull { item ->
            when (val kind = deleteConflictKind(item.table, item.op, checkNotNull(item.answer))) {
                DeleteConflictKind.CHANGED_DELETED_RECORD, DeleteConflictKind.DELETED_CHANGED_RECORD -> recordConflict(item, kind, plant)
                else -> null
            }
        }
        val ofPlant = deletedPlantItems(items)
        return records + listOfNotNull(
            ofPlant.takeIf { it.isNotEmpty() }?.let { group ->
                val changed = group.filter { it.table != SyncTable.PLANTS.stored }.map { it.table to it.localId }.distinct().size
                DeleteConflict(DeleteConflictKind.CHANGED_DELETED_PLANT, plantId, plant.name, null, changed, group)
            },
        )
    }

    /** Plants of the active partition this device deleted while another device changed them; their deletion waits for the user. */
    suspend fun deletedPlants(): List<DeleteConflict> = dao.deletedPlantConflicts().mapNotNull { item ->
        if (deleteConflictKind(item.table, item.op, checkNotNull(item.answer)) != DeleteConflictKind.DELETED_CHANGED_PLANT) return@mapNotNull null
        try {
            val answer = answerOf(checkNotNull(item.answer))
            val records = answer.children?.values?.sumOf { it.jsonArray.size } ?: 0
            DeleteConflict(
                DeleteConflictKind.DELETED_CHANGED_PLANT, item.plantId, plantValues(checkNotNull(answer.row)).name, null, records, listOf(item),
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Applies [choice] to [conflict] in one transaction and returns the photos whose files the
     * caller deletes, or null, changing nothing, when the conflict is gone or is no longer the one
     * shown (another pick, a sign-out, a newer answer, another change of the plant meanwhile).
     */
    suspend fun resolve(conflict: DeleteConflict, choice: DeleteChoice): List<String>? = database.write {
        val now = when (conflict.kind) {
            DeleteConflictKind.CHANGED_DELETED_PLANT -> deletedPlantItems(dao.conflictsOf(conflict.plantId))
            DeleteConflictKind.DELETED_CHANGED_PLANT -> dao.deletedPlantConflicts().filter { it.plantId == conflict.plantId }
            else -> conflict.items.mapNotNull { item -> dao.item(item.seq)?.takeIf { it.state == SyncState.CONFLICT.stored } }
        }
        if (now.map { it.seq to it.answer } != conflict.items.map { it.seq to it.answer }) return@write null
        val shown = conflict.kind == DeleteConflictKind.DELETED_CHANGED_PLANT || database.plantDao().getById(conflict.plantId) != null
        if (!shown) return@write null
        when (conflict.kind) {
            DeleteConflictKind.CHANGED_DELETED_RECORD -> changedDeletedRecord(conflict.items.single(), choice)
            DeleteConflictKind.DELETED_CHANGED_RECORD -> deletedChangedRecord(conflict.items.single(), choice)
            DeleteConflictKind.CHANGED_DELETED_PLANT -> changedDeletedPlant(conflict.plantId, conflict.items, choice)
            DeleteConflictKind.DELETED_CHANGED_PLANT -> deletedChangedPlant(conflict.items.single(), choice)
        }
    }

    private fun deletedPlantItems(items: List<SyncQueueEntity>) =
        items.filter { deleteConflictKind(it.table, it.op, checkNotNull(it.answer)) == DeleteConflictKind.CHANGED_DELETED_PLANT }

    private suspend fun recordConflict(item: SyncQueueEntity, kind: DeleteConflictKind, plant: PlantEntity): DeleteConflict? {
        // A photo follows its record and its plant; on its own it is the photo card's (docs/photo-storage.md).
        val table = SyncTable.entries.firstOrNull { it.stored == item.table }?.takeIf { it != SyncTable.PHOTOS } ?: return null
        val values: Any = if (kind == DeleteConflictKind.CHANGED_DELETED_RECORD) {
            localValuesOf(dao, table, item) ?: return null
        } else {
            try {
                rowValues(table, checkNotNull(answerOf(checkNotNull(item.answer)).row))
            } catch (e: Exception) {
                return null
            }
        }
        return DeleteConflict(kind, item.plantId, plant.name, recordValuesOf(values, item), 0, listOf(item))
    }

    /**
     * SYNC-07. [DeleteChoice.DELETE] (삭제 유지) takes the record off this device and sends nothing.
     * [DeleteChoice.KEEP] (되살리기) sends this device's record again on the tombstone's version,
     * which brings it back on the server with the same id.
     */
    private suspend fun changedDeletedRecord(item: SyncQueueEntity, choice: DeleteChoice): List<String> {
        val tombstone = checkNotNull(answerOf(checkNotNull(item.answer)).row)
        dao.deleteItemsOf(item.table, item.localId)
        if (choice == DeleteChoice.KEEP) {
            dao.confirm(item.table, item.localId, tombstone.version())
            database.queueChange(SyncTable.entries.first { it.stored == item.table }, item.plantId, item.localId)
            return emptyList()
        }
        dao.forgetRow(item.table, item.localId)
        return when (item.table) {
            SyncTable.SCHEDULES.stored -> emptyList<String>().also { pull.deleteSchedule(item.plantId) }
            SyncTable.CARE_EVENTS.stored -> emptyList<String>().also { pull.deleteEvent(item.localId) }
            SyncTable.FERTILIZING_SCHEDULES.stored, SyncTable.REPOTTING_SCHEDULES.stored -> emptyList<String>().also {
                pull.deleteCareSchedule(item.plantId, checkNotNull(SyncTable.entries.single { it.stored == item.table }.careType).stored)
            }
            SyncTable.CARE_COMPLETIONS.stored -> emptyList<String>().also { pull.deleteCareCompletion(item.localId) }
            SyncTable.GROWTH_RECORDS.stored -> pull.photosOfRecord(item.localId).also {
                pull.deletePhotosOfRecord(item.localId)
                pull.deleteGrowthRecord(item.localId)
            }
            else -> error("a plant's deletion is a plant conflict")
        }
    }

    /**
     * SYNC-08. [DeleteChoice.DELETE] (그래도 삭제) sends the deletion again on the version the other
     * device left. [DeleteChoice.KEEP] (삭제 취소) writes the other device's record here and sends nothing.
     */
    private suspend fun deletedChangedRecord(item: SyncQueueEntity, choice: DeleteChoice): List<String> {
        val row = checkNotNull(answerOf(checkNotNull(item.answer)).row)
        val table = SyncTable.entries.first { it.stored == item.table }
        dao.deleteItemsOf(item.table, item.localId)
        dao.confirm(item.table, item.localId, row.version())
        if (choice == DeleteChoice.DELETE) {
            database.queueDelete(table, item.plantId, item.localId)
            return emptyList()
        }
        when (val values = rowValues(table, row)) {
            is WateringScheduleEntity -> pull.upsertSchedule(values.copy(plantId = item.plantId))
            is WateringEventEntity -> pull.upsertEvent(values.copy(id = item.localId, plantId = item.plantId))
            is GrowthRecordEntity -> pull.upsertGrowthRecord(values.copy(id = item.localId, plantId = item.plantId))
            is CareScheduleEntity -> pull.upsertCareSchedule(values.copy(plantId = item.plantId))
            is CareCompletionEntity -> pull.upsertCareCompletion(values.copy(id = item.localId, plantId = item.plantId))
            else -> error("a plant's deletion is a plant conflict")
        }
        return emptyList()
    }

    /**
     * SYNC-09, CF-3. [DeleteChoice.DELETE] (식물 삭제 유지) takes the plant off this device with
     * everything under it, this device's waiting records too, and sends nothing: the server already
     * deleted it. [DeleteChoice.KEEP] (식물 되살리기) sends the plant on its tombstone's version, which
     * brings it back with the records deleted together with it, and then this device's records, each
     * a new change on the version [reconcileRevived] settles when the plant's return is answered.
     */
    private suspend fun changedDeletedPlant(plantId: Long, items: List<SyncQueueEntity>, choice: DeleteChoice): List<String> {
        val key = plantId.toString()
        if (choice == DeleteChoice.DELETE) {
            val dropped = pull.photosOfPlant(plantId)
            dao.itemsUnder(plantId).forEach { dao.forgetRow(it.table, it.localId) }
            pull.forgetPlant(plantId)
            dao.deleteItemsUnder(plantId)
            pull.deletePlantAndRecords(plantId)
            return dropped
        }
        val answers = items.associate { it.seq to answerOf(checkNotNull(it.answer)) }
        // The plant's tombstone: the answer to the plant's own change, or the one a record's answer names.
        val tombstone = items.mapNotNull { item -> answers.getValue(item.seq).let { if (item.table == SyncTable.PLANTS.stored) it.row else it.plant } }
            .maxBy { it.version() }
        // What else waits under the plant (saved after the conflict, or never answered) goes after the
        // plant too, as it is; anything still waiting for the user's pick of another conflict stays.
        val conflictRows = items.map { it.table to it.localId }.toSet()
        val waiting = dao.itemsUnder(plantId).filter {
            it.table != SyncTable.PLANTS.stored && it.state != SyncState.CONFLICT.stored && (it.table to it.localId) !in conflictRows
        }
        dao.deleteItemsOf(SyncTable.PLANTS.stored, key)
        dao.confirm(SyncTable.PLANTS.stored, key, tombstone.version())
        database.queueChange(SyncTable.PLANTS, plantId, key) // first, so the plant is back before its records go
        waiting.forEach {
            dao.delete(it.seq)
            dao.insert(it.copy(seq = 0))
        }
        // A record deleted on its own stays deleted, and this change then meets its tombstone (SYNC-07).
        for (item in items.filter { it.table != SyncTable.PLANTS.stored }.distinctBy { it.table to it.localId }) {
            dao.deleteItemsOf(item.table, item.localId)
            val table = SyncTable.entries.first { it.stored == item.table }
            if (item.op == SyncOp.DELETE.stored) database.queueDelete(table, plantId, item.localId) else database.queueChange(table, plantId, item.localId)
        }
        return emptyList()
    }

    /**
     * A plant this device deleted that another device changed. [DeleteChoice.DELETE] (그래도 삭제)
     * sends the deletion again carrying what the server has now. [DeleteChoice.KEEP] (삭제 취소)
     * brings the plant and its records back here as the server has them and sends nothing.
     */
    private suspend fun deletedChangedPlant(item: SyncQueueEntity, choice: DeleteChoice): List<String> {
        val answer = answerOf(checkNotNull(item.answer))
        val plant = checkNotNull(answer.row)
        val children = answer.children ?: JsonObject(emptyMap())
        val key = item.plantId.toString()
        if (choice == DeleteChoice.DELETE) {
            dao.unsentDeletesUnder(item.plantId).forEach {
                dao.forgetRow(it.table, it.localId)
                dao.delete(it.seq)
            }
            dao.confirm(SyncTable.PLANTS.stored, key, plant.version())
            for ((table, rows) in children) {
                for (row in rows.jsonArray.map { it.jsonObject }) {
                    val id = row.getValue("id").jsonPrimitive.content
                    val local = pull.localIdOf(table, id) ?: id.also { dao.insertRow(SyncRowEntity(table, id, id)) }
                    dao.confirm(table, local, row.version())
                    dao.insert(
                        SyncQueueEntity(
                            userId = item.userId, table = table, localId = local, plantId = item.plantId, requestId = newUuid(), op = SyncOp.DELETE.stored,
                        ),
                    )
                }
            }
            dao.delete(item.seq)
            dao.insert(
                SyncQueueEntity(userId = item.userId, table = SyncTable.PLANTS.stored, localId = key, plantId = item.plantId, requestId = newUuid(), op = SyncOp.DELETE.stored),
            )
            return emptyList()
        }
        database.forgetDeletedPlant(item.plantId)
        val rows = buildJsonObject {
            put(SyncTable.PLANTS.stored, JsonArray(listOf(plant)))
            children.forEach { (table, list) -> put(table, list) }
        }
        database.writeServerRows(item.userId, serverSnapshotOf(rows))
        return emptyList()
    }
}
