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
}
