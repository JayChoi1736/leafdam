package app.leafdam.data

/** [location] is where the plant stands; null when not given. */
data class Plant(val id: Long, val name: String, val location: String? = null)

/** Saves, reads and changes plants in the local store only; no remote calls. */
class PlantRepository(database: LeafdamDatabase) {
    private val dao = database.plantDao()

    /** Stores [name] and [location] exactly as given. Rejects blank names. */
    suspend fun add(name: String, location: String? = null): Plant {
        require(name.isNotBlank()) { "Plant name must not be blank" }
        val id = dao.insert(PlantEntity(name = name, location = location))
        return Plant(id, name, location)
    }

    /**
     * Replaces the name and location of the plant with [Plant.id]. Rejects blank names and fails
     * if no plant has that id.
     */
    suspend fun update(plant: Plant) {
        require(plant.name.isNotBlank()) { "Plant name must not be blank" }
        check(dao.update(plant.id, plant.name, plant.location) == 1) { "No plant with id ${plant.id}" }
    }

    /** The plant with [id], or null when none is saved. */
    suspend fun get(id: Long): Plant? = dao.getById(id)?.let { Plant(it.id, it.name, it.location) }

    /** All saved plants, oldest first. */
    suspend fun getAll(): List<Plant> = dao.getAll().map { Plant(it.id, it.name, it.location) }
}
