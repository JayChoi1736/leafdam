package app.leafdam.data

import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.dueStatus
import app.leafdam.schedule.recordedDateAt
import kotlinx.datetime.TimeZone

/**
 * Care besides watering that a plant can have a schedule for (docs/care-schedules.md). [stored] is
 * the value kept on the device and the server; never change it. [maxIntervalDays] is the longest
 * interval the form and the server accept.
 */
enum class CareType(internal val stored: String, internal val scheduleTable: SyncTable, val maxIntervalDays: Int) {
    FERTILIZING("fertilizing", SyncTable.FERTILIZING_SCHEDULES, 365),
    REPOTTING("repotting", SyncTable.REPOTTING_SCHEDULES, 1095),
    ;

    internal companion object {
        fun fromStored(value: String): CareType = entries.firstOrNull { it.stored == value } ?: error("Unknown care type '$value'")
    }
}

/** Plant [plantId] gets [type] every [intervalDays] days, next on [nextDueEpochDay], like [WateringSchedule]. */
data class CareSchedule(val plantId: Long, val type: CareType, val intervalDays: Int, val nextDueEpochDay: Long)

/**
 * The user marked plant [plantId]'s [type] due on [closedDueEpochDay] done at [occurredAtEpochMillis],
 * which shows in history on [recordedDate] (WD-2), and the schedule moved to [dueAfterEpochDay].
 * [canceledAtEpochMillis] is set when the user took it back; it stays in history.
 */
data class CareCompletion(
    val id: String,
    val plantId: Long,
    val type: CareType,
    val occurredAtEpochMillis: Long,
    val recordedDate: RecordedDate.Fixed,
    val closedDueEpochDay: Long,
    val dueAfterEpochDay: Long,
    val canceledAtEpochMillis: Long? = null,
) {
    val isCanceled: Boolean get() = canceledAtEpochMillis != null
}

/** Result of [CareRepository.complete]. */
sealed interface CareCloseResult {
    /** [completion] is stored and the schedule's due date is now [nextDueEpochDay]. Also returned when its id was already stored. */
    data class Closed(val completion: CareCompletion, val nextDueEpochDay: Long) : CareCloseResult

    /** The tapped due date is no longer the schedule's: an earlier tap or another screen closed it. Nothing changed. */
    data object AlreadyClosed : CareCloseResult

    /** The tapped care is not due yet in the current zone. Nothing changed. */
    data object NotDueYet : CareCloseResult

    /** The plant has no schedule of that type. Nothing changed. */
    data object NoSchedule : CareCloseResult
}

/**
 * CF-4 for fertilizing and repotting: a day with more than one completion of [type] that is not
 * canceled, as [SameDayCompletions] is for watering. [completions] are oldest first and [repeat], the
 * latest, is the one "하나 지우기" deletes, the same one on every device of the account.
 */
data class CareSameDay(val type: CareType, val epochDay: Long, val completions: List<CareCompletion>) {
    val repeat: CareCompletion get() = completions.last()
}

/**
 * The days of [history] with two or more active completions of one type, oldest day first. Ties of
 * the same instant order by server id ([serverIds]), as [sameDayCompletions] does.
 */
internal fun careSameDay(history: List<CareCompletion>, serverIds: Map<String, String>): List<CareSameDay> = history
    .filter { !it.isCanceled }
    .sortedWith(compareBy<CareCompletion> { it.occurredAtEpochMillis }.thenBy { serverIds[it.id] ?: it.id })
    .groupBy { it.type to it.recordedDate.epochDay }
    .filterValues { it.size > 1 }
    .map { (key, completions) -> CareSameDay(key.first, key.second, completions) }
    .sortedWith(compareBy({ it.epochDay }, { it.type.ordinal }))

/**
 * Fertilizing and repotting schedules and their history for the active partition's plants, kept the
 * way watering is (docs/care-schedules.md). An account's changes go into its change queue in the same
 * transaction; no remote calls.
 */
class CareRepository(private val database: LeafdamDatabase) {
    private val dao = database.careDao()
    private val plants = database.plantDao()

    /**
     * Stores [schedule] as the plant's only schedule of its type, replacing any earlier one. Fails if
     * the plant is not in the active partition. Rejects an interval outside 1..[CareType.maxIntervalDays],
     * which the server would refuse.
     */
    suspend fun saveSchedule(schedule: CareSchedule) {
        storeSchedule(schedule, expected = null)
    }

    /**
     * Stores [replacement] only while the plant's stored schedule of that type still equals [expected];
     * returns false and changes nothing otherwise (no schedule, or it changed since [expected] was
     * read). Same checks and change queue as [saveSchedule], in one transaction.
     */
    suspend fun replaceSchedule(expected: CareSchedule, replacement: CareSchedule): Boolean {
        require(expected.plantId == replacement.plantId && expected.type == replacement.type) {
            "A schedule is replaced by one of the same plant and type"
        }
        return storeSchedule(replacement, expected)
    }

    /** [saveSchedule] and [replaceSchedule]: [expected] null stores [schedule] whatever is stored. False: [expected] is not what is stored. */
    private suspend fun storeSchedule(schedule: CareSchedule, expected: CareSchedule?): Boolean {
        require(schedule.intervalDays in 1..schedule.type.maxIntervalDays) {
            "${schedule.type} interval must be 1..${schedule.type.maxIntervalDays} days"
        }
        return database.write {
            if (expected != null && scheduleFor(schedule.plantId, schedule.type) != expected) return@write false
            checkNotNull(plants.getById(schedule.plantId)) { "No plant with id ${schedule.plantId}" }
            dao.upsertSchedule(CareScheduleEntity(schedule.plantId, schedule.type.stored, schedule.intervalDays, schedule.nextDueEpochDay))
            database.queueChange(schedule.type.scheduleTable, schedule.plantId, schedule.plantId.toString())
            true
        }
    }

    /** Plant [plantId]'s schedule of [type], or null when none is saved in the active partition. */
    suspend fun scheduleFor(plantId: Long, type: CareType): CareSchedule? = dao.schedule(plantId, type.stored)?.toSchedule()

    /** Every care schedule of the active partition, by plant and type. */
    suspend fun schedules(): List<CareSchedule> = dao.schedules().map { it.toSchedule() }

    /**
     * Marks plant [plantId]'s [type] due on [dueEpochDay] done at [nowMillis] in the device's current
     * [zone] (WD-1, WD-2), in one transaction: stores completion [completionId] and moves the schedule
     * to the action day plus the interval (WD-3). Safe to repeat, as WateringRepository.close: a
     * second tap finds the schedule moved ([CareCloseResult.AlreadyClosed]), the same id returns the
     * stored result.
     */
    suspend fun complete(
        plantId: Long,
        type: CareType,
        dueEpochDay: Long,
        completionId: String,
        nowMillis: Long,
        zone: TimeZone,
    ): CareCloseResult {
        require(completionId.isNotBlank()) { "Care completion id must not be blank" }
        return database.write {
            dao.completion(completionId)?.toCompletion()?.let { stored ->
                require(stored.plantId == plantId && stored.type == type) { "Completion id '$completionId' belongs to other care" }
                return@write CareCloseResult.Closed(stored, stored.dueAfterEpochDay)
            }
            val schedule = scheduleFor(plantId, type) ?: return@write CareCloseResult.NoSchedule
            if (schedule.nextDueEpochDay != dueEpochDay) return@write CareCloseResult.AlreadyClosed
            val recorded = recordedDateAt(nowMillis, zone)
            if (schedule.dueStatus(recorded.epochDay) == DueStatus.UPCOMING) return@write CareCloseResult.NotDueYet
            val next = recorded.epochDay + schedule.intervalDays // WD-3: action day + interval
            val entity = CareCompletionEntity(
                completionId, plantId, type.stored, nowMillis, recorded.epochDay, recorded.zoneId, dueEpochDay, next,
            )
            check(dao.insertCompletion(entity) != -1L)
            dao.upsertSchedule(CareScheduleEntity(plantId, type.stored, schedule.intervalDays, next))
            queueCompletionAndSchedule(plantId, type, completionId)
            CareCloseResult.Closed(entity.toCompletion(), next)
        }
    }

    /**
     * Takes completion [completionId] back after the user confirmed: marks it canceled (it stays in
     * history) and puts the schedule back on the due date it closed. Only the latest active
     * completion of its plant and type, and only while the schedule still has the due date it set.
     * Canceling twice returns [EditResult.Unchanged].
     */
    suspend fun cancel(completionId: String, nowMillis: Long): EditResult = database.write {
        val completion = dao.completion(completionId)?.toCompletion() ?: return@write EditResult.Refused(EditRefusal.NOT_FOUND)
        if (completion.isCanceled) return@write EditResult.Unchanged
        cancelRefusal(completion)?.let { return@write EditResult.Refused(it) }
        val schedule = checkNotNull(scheduleFor(completion.plantId, completion.type))
        check(dao.cancel(completionId, nowMillis) == 1)
        dao.upsertSchedule(CareScheduleEntity(completion.plantId, completion.type.stored, schedule.intervalDays, completion.closedDueEpochDay))
        queueCompletionAndSchedule(completion.plantId, completion.type, completionId)
        EditResult.Done(completion.closedDueEpochDay)
    }

    /** The completion of plant [plantId]'s [type] that [cancel] would accept, or null. */
    suspend fun cancelable(plantId: Long, type: CareType): CareCompletion? =
        dao.latestActive(plantId, type.stored)?.toCompletion()?.takeIf { cancelRefusal(it) == null }

    /** Whether a completion that is not canceled, of any type and plant, was recorded on [epochDay] (WD-2). */
    suspend fun recordedOn(epochDay: Long): Boolean = dao.hasActiveOn(epochDay)

    /** Fertilizing and repotting history of [plantId], canceled ones included, oldest first by instant. */
    suspend fun historyFor(plantId: Long): List<CareCompletion> = dao.completionsOf(plantId).map { it.toCompletion() }

    /** The CF-4 days of [plantId]'s care history ([careSameDay]), in the order every device of the account shares. */
    suspend fun sameDayFor(plantId: Long): List<CareSameDay> = careSameDay(
        historyFor(plantId),
        database.syncDao().rowsOfCareCompletions(plantId).associate { it.localId to it.serverId },
    )

    /**
     * CF-4 "하나 지우기": deletes completion [completionId] when another active completion of the same
     * plant and type stays on its day, as WateringRepository.deleteRepeat does. The schedule stays.
     */
    suspend fun deleteRepeat(completionId: String): DeleteRepeatResult = database.write {
        val completion = dao.completion(completionId) ?: return@write DeleteRepeatResult.NOT_A_REPEAT
        if (sameDayFor(completion.plantId).none { day -> day.completions.any { it.id == completionId } }) {
            return@write DeleteRepeatResult.NOT_A_REPEAT
        }
        val queued = database.syncDao().itemsOf(SyncTable.CARE_COMPLETIONS.stored, completionId)
        if (queued.any { it.state == SyncState.CONFLICT.stored }) return@write DeleteRepeatResult.WAITS_FOR_CONFLICT
        check(dao.deleteCompletion(completionId) == 1)
        database.queueDelete(SyncTable.CARE_COMPLETIONS, completion.plantId, completionId)
        DeleteRepeatResult.DELETED
    }

    private suspend fun cancelRefusal(completion: CareCompletion): EditRefusal? {
        if (completion.isCanceled || dao.latestActive(completion.plantId, completion.type.stored)?.id != completion.id) {
            return EditRefusal.NOT_LATEST
        }
        val schedule = scheduleFor(completion.plantId, completion.type) ?: return EditRefusal.SCHEDULE_CHANGED
        return if (schedule.nextDueEpochDay != completion.dueAfterEpochDay) EditRefusal.SCHEDULE_CHANGED else null
    }

    /** A completion and the schedule it moved go to the account's server together (in the caller's transaction). */
    private suspend fun queueCompletionAndSchedule(plantId: Long, type: CareType, completionId: String) {
        database.queueChange(SyncTable.CARE_COMPLETIONS, plantId, completionId)
        database.queueChange(type.scheduleTable, plantId, plantId.toString())
    }
}

internal fun CareScheduleEntity.toSchedule() = CareSchedule(plantId, CareType.fromStored(careType), intervalDays, nextDueEpochDay)

internal fun CareCompletionEntity.toCompletion() = CareCompletion(
    id, plantId, CareType.fromStored(careType), occurredAtEpochMillis, RecordedDate.Fixed(recordedEpochDay, recordedZoneId),
    closedDueEpochDay, dueAfterEpochDay, canceledAtEpochMillis,
)
