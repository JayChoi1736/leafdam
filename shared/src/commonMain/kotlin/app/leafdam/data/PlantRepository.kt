package app.leafdam.data

/** [location] is where the plant stands; null when not given. */
data class Plant(val id: Long, val name: String, val location: String? = null)

/**
 * Saves, reads and changes plants of the active partition (AccountPartitions) in the local store;
 * another account's plant reads as missing. Changes of an account's plant also go into its change
 * queue in the same transaction (ChangeQueue); nothing here calls the server.
 */
class PlantRepository(private val database: LeafdamDatabase) {
    private val dao = database.plantDao()
    private val partitions = database.partitionDao()

    /** Stores [name] and [location] exactly as given, in the active partition, and queues it for that account's server. Rejects blank names. */
    suspend fun add(name: String, location: String? = null): Plant {
        require(name.isNotBlank()) { "Plant name must not be blank" }
        val id = database.write {
            dao.insert(PlantEntity(name = name, location = location, userId = partitions.active()?.userId)).also {
                database.queueChange(SyncTable.PLANTS, it, it.toString())
            }
        }
        return Plant(id, name, location)
    }

    /**
     * Replaces the name and location of the plant with [Plant.id]. Rejects blank names and fails
     * if no plant of the active partition has that id.
     */
    suspend fun update(plant: Plant) {
        require(plant.name.isNotBlank()) { "Plant name must not be blank" }
        database.write {
            check(dao.update(plant.id, plant.name, plant.location) == 1) { "No plant with id ${plant.id}" }
            database.queueChange(SyncTable.PLANTS, plant.id, plant.id.toString())
        }
    }

    /** The plant with [id], or null when none is saved in the active partition. */
    suspend fun get(id: Long): Plant? = dao.getById(id)?.let { Plant(it.id, it.name, it.location) }

    /** All plants of the active partition, oldest first. */
    suspend fun getAll(): List<Plant> = dao.getAll().map { Plant(it.id, it.name, it.location) }

    /**
     * Deletes plant [id] of the active partition with its schedule, watering history, growth records
     * and photo metadata, in one transaction. For an account the deletion goes into its change queue
     * there and reaches its other devices; the server keeps a tombstone (docs/sync-conflicts.md, CF-3).
     * A plant with a record waiting on a conflict stays until that is resolved.
     */
    suspend fun delete(id: Long): PlantDeleteResult = database.write {
        dao.getById(id) ?: return@write PlantDeleteResult.NotFound
        if (database.syncDao().conflictUnder(id)) return@write PlantDeleteResult.WaitsForConflict
        val pull = database.pullDao()
        val photoIds = pull.photosOfPlant(id)
        database.queuePlantDelete(id) // reads the records, so before they go
        pull.deletePhotosOfPlant(id)
        pull.deleteGrowthRecordsOfPlant(id)
        pull.deleteEventsOfPlant(id)
        pull.deleteSchedule(id)
        pull.deletePlant(id)
        PlantDeleteResult.Deleted(photoIds)
    }
}

/** What [PlantRepository.delete] did. */
sealed interface PlantDeleteResult {
    /** Deleted with everything under it. The files of photos [photoIds] are the caller's to delete. */
    data class Deleted(val photoIds: List<String>) : PlantDeleteResult

    /** A change of the plant or of a record under it waits for the user's pick of a sync conflict; nothing changed. */
    data object WaitsForConflict : PlantDeleteResult

    /** No plant of the active partition has the id; nothing changed. */
    data object NotFound : PlantDeleteResult
}
