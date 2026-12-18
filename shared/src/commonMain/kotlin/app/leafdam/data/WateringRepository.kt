package app.leafdam.data

import app.leafdam.schedule.epochDayAt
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
 */
data class WateringEvent(
    val id: String,
    val plantId: Long,
    val kind: WateringEventKind,
    val occurredAtEpochMillis: Long,
    val recordedDate: RecordedDate,
)

/** Saves and reads watering history from the local store only; no remote calls. */
class WateringRepository(database: LeafdamDatabase) {
    private val dao = database.wateringEventDao()

    /**
     * Stores [event] once. Saving an event whose id is already stored changes nothing, even if
     * the other fields (kind included) differ, and returns false. Fails if [event] names a plant
     * that does not exist. Rejects a blank id, a [RecordedDate.Legacy] date, and a fixed date
     * that is not the date of [WateringEvent.occurredAtEpochMillis] in its zone.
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
        return dao.insert(entity) != -1L
    }

    /** Watering history of [plantId], every kind, oldest first by instant. */
    suspend fun historyFor(plantId: Long): List<WateringEvent> =
        dao.getForPlant(plantId).map {
            WateringEvent(it.id, it.plantId, WateringEventKind.fromStored(it.kind), it.occurredAtEpochMillis, it.recordedDate())
        }

    private fun WateringEventEntity.recordedDate(): RecordedDate = when {
        recordedEpochDay != null && recordedZoneId != null -> RecordedDate.Fixed(recordedEpochDay, recordedZoneId)
        recordedEpochDay == null && recordedZoneId == null -> RecordedDate.Legacy
        else -> error("Watering event '$id' has half a recorded date")
    }
}
