package app.leafdam

/**
 * The plants whose place was last chosen in a form, the latest first, kept on this device. Only their
 * ids: the place is read from the plant, so it is never offered in another partition and goes with
 * the plant.
 */
class RecentPlaces(plantIds: List<Long>, private val save: (List<Long>) -> Unit) {
    var plantIds = plantIds
        private set

    fun chosenFor(plantId: Long) {
        plantIds = listOf(plantId) + (plantIds - plantId)
        save(plantIds)
    }
}
