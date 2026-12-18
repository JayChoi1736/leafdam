package app.leafdam.data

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

/** Plant [plantId] was watered, snoozed or skipped ([kind]) at [occurredAtEpochMillis] (UTC instant). */
data class WateringEvent(
    val id: String,
    val plantId: Long,
    val kind: WateringEventKind,
    val occurredAtEpochMillis: Long,
)

/** Saves and reads watering history from the local store only; no remote calls. */
class WateringRepository(database: LeafdamDatabase) {
    private val dao = database.wateringEventDao()

    /**
     * Stores [event] once. Saving an event whose id is already stored changes nothing, even if
     * the other fields (kind included) differ, and returns false. Fails if [event] names a plant
     * that does not exist. Rejects a blank id.
     */
    suspend fun record(event: WateringEvent): Boolean {
        require(event.id.isNotBlank()) { "Watering event id must not be blank" }
        val entity = WateringEventEntity(event.id, event.plantId, event.occurredAtEpochMillis, event.kind.stored)
        return dao.insert(entity) != -1L
    }

    /** Watering history of [plantId], every kind, oldest first. */
    suspend fun historyFor(plantId: Long): List<WateringEvent> =
        dao.getForPlant(plantId).map {
            WateringEvent(it.id, it.plantId, WateringEventKind.fromStored(it.kind), it.occurredAtEpochMillis)
        }
}
