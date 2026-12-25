package app.leafdam.data

import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.dueStatus
import app.leafdam.schedule.epochDayAt
import app.leafdam.schedule.nextDueAfter
import app.leafdam.schedule.recordedDateAt
import kotlinx.datetime.TimeZone

/** What the user did about a due watering. [stored] is the value kept in the database; never change it. */
enum class WateringEventKind(internal val stored: String) {
    COMPLETED("completed"),
    SNOOZED("snoozed"),
    SKIPPED("skipped"),
    ;

    internal companion object {
        fun fromStored(value: String): WateringEventKind =
            entries.firstOrNull { it.stored == value } ?: error("Unknown watering event kind '$value'")
    }
}

/** The date an event belongs to in history (WD-2). Build a new one with recordedDateAt. */
sealed interface RecordedDate {
    /**
     * Fixed when recorded: the calendar date [epochDay] in the device zone [zoneId] at that
     * moment. Later zone changes do not move it.
     */
    data class Fixed(val epochDay: Long, val zoneId: String) : RecordedDate

    /**
     * Recorded before schema V5, which kept only the instant. The zone at recording is unknown,
     * so the date is not fixed. Never stored for new events. Display rules: historyDay.
     */
    data object Legacy : RecordedDate
}

/**
 * Plant [plantId] was watered, snoozed or skipped ([kind]) at [occurredAtEpochMillis] (UTC
 * instant), which shows in history on [recordedDate].
 *
 * Events recorded through [WateringRepository.close] also know the due date they closed
 * ([closedDueEpochDay]) and the due date they set ([dueAfterEpochDay]). [canceledAtEpochMillis]
 * and [correctedAtEpochMillis] are set when the user canceled the event or changed its kind.
 */
data class WateringEvent(
    val id: String,
    val plantId: Long,
    val kind: WateringEventKind,
    val occurredAtEpochMillis: Long,
    val recordedDate: RecordedDate,
    val closedDueEpochDay: Long? = null,
    val dueAfterEpochDay: Long? = null,
    val canceledAtEpochMillis: Long? = null,
    val correctedAtEpochMillis: Long? = null,
) {
    val isCanceled: Boolean get() = canceledAtEpochMillis != null
}

/** Result of [WateringRepository.close]. */
sealed interface CloseResult {
    /** [event] is stored and the schedule's due date is now [nextDueEpochDay]. Also returned when [event]'s id was already stored. */
    data class Closed(val event: WateringEvent, val nextDueEpochDay: Long) : CloseResult

    /** The plant's open watering is no longer on the tapped due date: an earlier tap or another screen closed it. Nothing changed. */
    data object AlreadyClosed : CloseResult

    /** The tapped watering is not due yet in the current zone. Nothing changed. */
    data object NotDueYet : CloseResult

    /** The plant has no schedule. Nothing changed. */
    data object NoSchedule : CloseResult
}

/** Why an event cannot be corrected or canceled. */
enum class EditRefusal {
    NOT_FOUND,

    /** Recorded before V7 or without a schedule: the due date it closed is unknown. */
    UNKNOWN_CLOSED_DUE,

    /** A later event of the same plant is still active. Only the latest one can change. */
    NOT_LATEST,

    /** The schedule's due date is no longer the one this event set (the schedule was edited). */
    SCHEDULE_CHANGED,
}

/** Result of [WateringRepository.cancel] and [WateringRepository.correct]. */
sealed interface EditResult {
    /** Applied; the schedule's due date is now [nextDueEpochDay]. */
    data class Done(val nextDueEpochDay: Long) : EditResult

    /** Already in the requested state (canceled before, or already of that kind). Nothing changed. */
    data object Unchanged : EditResult

    data class Refused(val reason: EditRefusal) : EditResult
}

/**
 * CF-4: a day of a plant's history with more than one completion that is not canceled, by the fixed
 * recorded date (WD-2). Two devices that both watered the plant offline that day keep both records
 * (SYNC-05). [events] are oldest first; [repeat] is the latest, the one "하나 지우기" deletes. Every
 * device of the account orders them the same way, so two devices that each delete one delete the
 * same record and one is left.
 */
data class SameDayCompletions(val epochDay: Long, val events: List<WateringEvent>) {
    val repeat: WateringEvent get() = events.last()
}

/**
 * The days of [history] (any order) with two or more active completions, oldest day first. Records
 * of the same instant order by server id ([serverIds], local id to server id): the local id is not
 * the same on every device (the device that made a record keys it `w-…`, the others mostly by its
 * server id). A record with no server id (no account, so on this device only) orders by local id.
 */
internal fun sameDayCompletions(history: List<WateringEvent>, serverIds: Map<String, String>): List<SameDayCompletions> = history
    .filter { it.kind == WateringEventKind.COMPLETED && !it.isCanceled && it.recordedDate is RecordedDate.Fixed }
    .sortedWith(compareBy<WateringEvent> { it.occurredAtEpochMillis }.thenBy { serverIds[it.id] ?: it.id })
    .groupBy { (it.recordedDate as RecordedDate.Fixed).epochDay }
    .filterValues { it.size > 1 }
    .map { (day, events) -> SameDayCompletions(day, events) }
    .sortedBy { it.epochDay }

/** Result of [WateringRepository.deleteRepeat]. */
enum class DeleteRepeatResult {
    DELETED,

    /** Not a completion that shares its day with another one (any more). Nothing changed. */
    NOT_A_REPEAT,

    /** The record waits on a conflict (CF-1); resolve that first. Nothing changed. */
    WAITS_FOR_CONFLICT,
}

/**
 * The due date the schedule gets if this event's kind were [kind], with the schedule's current
 * [intervalDays]: the WD-3/4/5 rule applied to the watering it closed on its own action day (the
 * fixed recorded date, WD-2). Null when the closed due date is unknown.
 */
fun WateringEvent.dueAfterIfKind(kind: WateringEventKind, intervalDays: Int): Long? {
    val closedDue = closedDueEpochDay ?: return null
    val actionDay = (recordedDate as? RecordedDate.Fixed)?.epochDay ?: return null
    return WateringSchedule(plantId, intervalDays, closedDue).nextDueAfter(kind, actionDay)
}

/**
 * Saves and reads watering history of the active partition's plants from the local store. An
 * account's changes also go into its change queue in the same transaction; no remote calls.
 */
class WateringRepository(private val database: LeafdamDatabase) {
    private val dao = database.wateringEventDao()
    private val schedules = database.wateringScheduleDao()
    private val plants = database.plantDao()

    /**
     * Stores [event] once, without touching the schedule. Saving an event whose id is already
     * stored changes nothing, even if the other fields (kind included) differ, and returns false.
     * Fails if [event] names a plant that is not in the active partition. Rejects a blank id, a
     * [RecordedDate.Legacy] date, and a fixed date that is not the date of
     * [WateringEvent.occurredAtEpochMillis] in its zone. The V7 fields of [event] are ignored.
     * Screens use [close].
     */
    suspend fun record(event: WateringEvent): Boolean {
        require(event.id.isNotBlank()) { "Watering event id must not be blank" }
        val date = event.recordedDate
        require(date is RecordedDate.Fixed) { "New watering events need the date at recording" }
        require(date.epochDay == epochDayAt(event.occurredAtEpochMillis, TimeZone.of(date.zoneId))) {
            "Recorded date ${date.epochDay} is not the date of the event in ${date.zoneId}"
        }
        val entity = WateringEventEntity(
            event.id, event.plantId, event.occurredAtEpochMillis, event.kind.stored, date.epochDay, date.zoneId,
        )
        return database.write {
            checkNotNull(plants.getById(event.plantId)) { "No plant with id ${event.plantId}" }
            (dao.insert(entity) != -1L).also { added ->
                if (added) database.queueChange(SyncTable.CARE_EVENTS, event.plantId, event.id)
            }
        }
    }

    /**
     * Closes plant [plantId]'s open watering due on [dueEpochDay] as [kind] at [nowMillis] in the
     * device's current [zone] (WD-1, WD-2), in one transaction: stores event [eventId] and moves
     * the schedule to the WD-3/4/5 next due date counted from the action day.
     *
     * Safe to repeat: a second call for the same watering (double tap, retry with a new id)
     * finds the schedule already moved and returns [CloseResult.AlreadyClosed]; a retry with the
     * same [eventId] returns the stored result. Neither adds a row.
     */
    suspend fun close(
        plantId: Long,
        dueEpochDay: Long,
        kind: WateringEventKind,
        eventId: String,
        nowMillis: Long,
        zone: TimeZone,
    ): CloseResult {
        require(eventId.isNotBlank()) { "Watering event id must not be blank" }
        return database.write {
            dao.getById(eventId)?.toEvent()?.let { stored ->
                require(stored.plantId == plantId) { "Event id '$eventId' belongs to another plant" }
                val dueAfter = stored.dueAfterEpochDay ?: return@write CloseResult.AlreadyClosed
                return@write CloseResult.Closed(stored, dueAfter)
            }
            val schedule = schedules.getForPlant(plantId)?.toSchedule() ?: return@write CloseResult.NoSchedule
            if (schedule.nextDueEpochDay != dueEpochDay) return@write CloseResult.AlreadyClosed
            val recorded = recordedDateAt(nowMillis, zone)
            if (schedule.dueStatus(recorded.epochDay) == DueStatus.UPCOMING) return@write CloseResult.NotDueYet
            val next = schedule.nextDueAfter(kind, recorded.epochDay)
            val entity = WateringEventEntity(
                eventId, plantId, nowMillis, kind.stored, recorded.epochDay, recorded.zoneId,
                closedDueEpochDay = dueEpochDay, dueAfterEpochDay = next,
            )
            check(dao.insert(entity) != -1L)
            schedules.upsert(WateringScheduleEntity(plantId, schedule.intervalDays, next))
            queueEventAndSchedule(plantId, eventId)
            CloseResult.Closed(entity.toEvent(), next)
        }
    }

    /**
     * Cancels event [eventId] after the user confirmed: marks it canceled (the row stays in
     * history) and puts the schedule back on the due date the event closed, so that watering is
     * open again. Only the plant's latest active event can be canceled, and only while the
     * schedule still has the due date it set. Canceling twice returns [EditResult.Unchanged].
     */
    suspend fun cancel(eventId: String, nowMillis: Long): EditResult = database.write {
        val event = dao.getById(eventId)?.toEvent() ?: return@write EditResult.Refused(EditRefusal.NOT_FOUND)
        if (event.isCanceled) return@write EditResult.Unchanged
        val schedule = editRefusal(event)?.let { return@write EditResult.Refused(it) } ?: scheduleOf(event)
        val reopened = checkNotNull(event.closedDueEpochDay)
        check(dao.cancel(eventId, nowMillis) == 1)
        schedules.upsert(WateringScheduleEntity(event.plantId, schedule.intervalDays, reopened))
        queueEventAndSchedule(event.plantId, eventId)
        EditResult.Done(reopened)
    }

    /**
     * Changes event [eventId]'s kind to [kind] after the user confirmed, keeping its instant and
     * recorded date, and moves the schedule to the due date [kind] would have set on that action
     * day ([dueAfterIfKind]). Same limits as [cancel]. The same kind again returns
     * [EditResult.Unchanged].
     */
    suspend fun correct(eventId: String, kind: WateringEventKind, nowMillis: Long): EditResult = database.write {
        val event = dao.getById(eventId)?.toEvent() ?: return@write EditResult.Refused(EditRefusal.NOT_FOUND)
        if (!event.isCanceled && event.kind == kind) return@write EditResult.Unchanged
        val schedule = editRefusal(event)?.let { return@write EditResult.Refused(it) } ?: scheduleOf(event)
        val next = checkNotNull(event.dueAfterIfKind(kind, schedule.intervalDays))
        check(dao.correct(eventId, kind.stored, next, nowMillis) == 1)
        schedules.upsert(WateringScheduleEntity(event.plantId, schedule.intervalDays, next))
        queueEventAndSchedule(event.plantId, eventId)
        EditResult.Done(next)
    }

    /** The event of [plantId] that [cancel] and [correct] would accept, or null. */
    suspend fun editableEvent(plantId: Long): WateringEvent? {
        val latest = dao.latestActiveForPlant(plantId)?.toEvent() ?: return null
        return latest.takeIf { editRefusal(it) == null }
    }

    /** Whether an event that is not canceled, of any kind and plant, was recorded on [epochDay] (WD-2). */
    suspend fun recordedOn(epochDay: Long): Boolean = dao.hasActiveOn(epochDay)

    /** Watering history of [plantId], every kind, canceled ones included, oldest first by instant. */
    suspend fun historyFor(plantId: Long): List<WateringEvent> = dao.getForPlant(plantId).map { it.toEvent() }

    /** The CF-4 days of [plantId]'s history ([sameDayCompletions]), in the order every device of the account shares. */
    suspend fun sameDayCompletionsFor(plantId: Long): List<SameDayCompletions> = sameDayCompletions(
        historyFor(plantId),
        database.syncDao().rowsOfEvents(plantId).associate { it.localId to it.serverId },
    )

    /**
     * CF-4 "하나 지우기": deletes completion [eventId] when another completion of the same plant that
     * is not canceled stays on the same recorded day ([sameDayCompletions]), so that day keeps one.
     * The schedule stays as it is: both closed the same watering on that day. For an account the
     * deletion goes into its change queue in the same transaction and reaches its other devices
     * (SYNC-05). A record whose change waits on a conflict stays until that is resolved.
     */
    suspend fun deleteRepeat(eventId: String): DeleteRepeatResult = database.write {
        val event = dao.getById(eventId) ?: return@write DeleteRepeatResult.NOT_A_REPEAT
        val repeats = sameDayCompletionsFor(event.plantId)
        if (repeats.none { day -> day.events.any { it.id == eventId } }) return@write DeleteRepeatResult.NOT_A_REPEAT
        val queued = database.syncDao().itemsOf(SyncTable.CARE_EVENTS.stored, eventId)
        if (queued.any { it.state == SyncState.CONFLICT.stored }) return@write DeleteRepeatResult.WAITS_FOR_CONFLICT
        check(dao.delete(eventId) == 1)
        database.queueDelete(SyncTable.CARE_EVENTS, event.plantId, eventId)
        DeleteRepeatResult.DELETED
    }

    private suspend fun editRefusal(event: WateringEvent): EditRefusal? {
        if (event.isCanceled) return EditRefusal.NOT_LATEST
        if (event.closedDueEpochDay == null || event.dueAfterEpochDay == null) return EditRefusal.UNKNOWN_CLOSED_DUE
        if (dao.latestActiveForPlant(event.plantId)?.id != event.id) return EditRefusal.NOT_LATEST
        val schedule = schedules.getForPlant(event.plantId) ?: return EditRefusal.SCHEDULE_CHANGED
        if (schedule.nextDueEpochDay != event.dueAfterEpochDay) return EditRefusal.SCHEDULE_CHANGED
        return null
    }

    private suspend fun scheduleOf(event: WateringEvent): WateringSchedule =
        checkNotNull(schedules.getForPlant(event.plantId)).toSchedule()

    /** An event and the schedule it moved go to the account's server together (in the caller's transaction). */
    private suspend fun queueEventAndSchedule(plantId: Long, eventId: String) {
        database.queueChange(SyncTable.CARE_EVENTS, plantId, eventId)
        database.queueChange(SyncTable.SCHEDULES, plantId, plantId.toString())
    }

    private fun WateringScheduleEntity.toSchedule() = WateringSchedule(plantId, intervalDays, nextDueEpochDay)
}

internal fun WateringEventEntity.toEvent() = WateringEvent(
    id, plantId, WateringEventKind.fromStored(kind), occurredAtEpochMillis, recordedDate(),
    closedDueEpochDay, dueAfterEpochDay, canceledAtEpochMillis, correctedAtEpochMillis,
)

private fun WateringEventEntity.recordedDate(): RecordedDate = when {
    recordedEpochDay != null && recordedZoneId != null -> RecordedDate.Fixed(recordedEpochDay, recordedZoneId)
    recordedEpochDay == null && recordedZoneId == null -> RecordedDate.Legacy
    else -> error("Watering event '$id' has half a recorded date")
}
