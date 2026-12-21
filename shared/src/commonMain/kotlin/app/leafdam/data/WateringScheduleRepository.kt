package app.leafdam.data

/**
 * Plant [plantId] is watered every [intervalDays] days, next on [nextDueEpochDay] (days since
 * 1970-01-01 as a calendar date, like kotlinx-datetime LocalDate.toEpochDays()).
 */
data class WateringSchedule(val plantId: Long, val intervalDays: Int, val nextDueEpochDay: Long)

/**
 * Saves, reads and changes watering schedules of the active partition's plants in the local store;
 * an account's changes also go into its change queue in the same transaction. No remote calls.
 */
class WateringScheduleRepository(private val database: LeafdamDatabase) {
    private val dao = database.wateringScheduleDao()
    private val plants = database.plantDao()

    /**
     * Stores [schedule] as the plant's only schedule, replacing any earlier one. Fails if the
     * plant is not in the active partition. Rejects an interval below one day.
     */
    suspend fun save(schedule: WateringSchedule) {
        store(schedule, expected = null)
    }

    /**
     * Stores [replacement] only while the plant's stored schedule still equals [expected]; returns false
     * and changes nothing otherwise (no schedule, or it changed since [expected] was read). Same checks
     * and change queue as [save], in one transaction.
     */
    suspend fun replace(expected: WateringSchedule, replacement: WateringSchedule): Boolean {
        require(expected.plantId == replacement.plantId) { "A schedule is replaced by one of the same plant" }
        return store(replacement, expected)
    }

    /** [save] and [replace]: [expected] null stores [schedule] whatever is stored. False: [expected] is not what is stored. */
    private suspend fun store(schedule: WateringSchedule, expected: WateringSchedule?): Boolean {
        require(schedule.intervalDays >= 1) { "Watering interval must be at least 1 day" }
        return database.write {
            if (expected != null && scheduleFor(schedule.plantId) != expected) return@write false
            checkNotNull(plants.getById(schedule.plantId)) { "No plant with id ${schedule.plantId}" }
            dao.upsert(WateringScheduleEntity(schedule.plantId, schedule.intervalDays, schedule.nextDueEpochDay))
            database.queueChange(SyncTable.SCHEDULES, schedule.plantId, schedule.plantId.toString())
            true
        }
    }

    /** The schedule of [plantId], or null when none is saved in the active partition. */
    suspend fun scheduleFor(plantId: Long): WateringSchedule? =
        dao.getForPlant(plantId)?.let { WateringSchedule(it.plantId, it.intervalDays, it.nextDueEpochDay) }

    /** Every schedule of the active partition, by plant id. */
    suspend fun getAll(): List<WateringSchedule> =
        dao.getAll().map { WateringSchedule(it.plantId, it.intervalDays, it.nextDueEpochDay) }
}
