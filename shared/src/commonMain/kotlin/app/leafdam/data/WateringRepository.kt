package app.leafdam.data

/** A completed watering of plant [plantId] at [completedAtEpochMillis] (UTC instant). */
data class WateringEvent(val id: String, val plantId: Long, val completedAtEpochMillis: Long)

/** Saves and reads watering history from the local store only; no remote calls. */
class WateringRepository(database: LeafdamDatabase) {
    private val dao = database.wateringEventDao()

    /**
     * Stores [event] once. Saving an event whose id is already stored changes nothing, even if
     * the other fields differ, and returns false. Fails if [event] names a plant that does not
     * exist. Rejects a blank id.
     */
    suspend fun record(event: WateringEvent): Boolean {
        require(event.id.isNotBlank()) { "Watering event id must not be blank" }
        return dao.insert(WateringEventEntity(event.id, event.plantId, event.completedAtEpochMillis)) != -1L
    }

    /** Watering history of [plantId], oldest first. */
    suspend fun historyFor(plantId: Long): List<WateringEvent> =
        dao.getForPlant(plantId).map { WateringEvent(it.id, it.plantId, it.completedAtEpochMillis) }
}
