package app.leafdam.data

/**
 * Plant [plantId] is watered every [intervalDays] days, next on [nextDueEpochDay] (days since
 * 1970-01-01 as a calendar date, like kotlinx-datetime LocalDate.toEpochDays()).
 */
data class WateringSchedule(val plantId: Long, val intervalDays: Int, val nextDueEpochDay: Long)

/** Saves, reads and changes watering schedules in the local store only; no remote calls. */
class WateringScheduleRepository(database: LeafdamDatabase) {
    private val dao = database.wateringScheduleDao()

    /**
     * Stores [schedule] as the plant's only schedule, replacing any earlier one. Fails if the
     * plant does not exist. Rejects an interval below one day.
     */
    suspend fun save(schedule: WateringSchedule) {
        require(schedule.intervalDays >= 1) { "Watering interval must be at least 1 day" }
        dao.upsert(WateringScheduleEntity(schedule.plantId, schedule.intervalDays, schedule.nextDueEpochDay))
    }

    /** The schedule of [plantId], or null when none is saved. */
    suspend fun scheduleFor(plantId: Long): WateringSchedule? =
        dao.getForPlant(plantId)?.let { WateringSchedule(it.plantId, it.intervalDays, it.nextDueEpochDay) }

    /** Every saved schedule, by plant id. */
    suspend fun getAll(): List<WateringSchedule> =
        dao.getAll().map { WateringSchedule(it.plantId, it.intervalDays, it.nextDueEpochDay) }
}
