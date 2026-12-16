package app.leafdam.data

data class Plant(val id: Long, val name: String)

/** Saves and reads plant names from the local store only; no remote calls. */
class PlantRepository(database: LeafdamDatabase) {
    private val dao = database.plantDao()

    /** Stores [name] exactly as given. Rejects blank names. */
    suspend fun add(name: String): Plant {
        require(name.isNotBlank()) { "Plant name must not be blank" }
        val id = dao.insert(PlantEntity(name = name))
        return Plant(id, name)
    }

    /** All saved plants, oldest first. */
    suspend fun getAll(): List<Plant> = dao.getAll().map { Plant(it.id, it.name) }
}
