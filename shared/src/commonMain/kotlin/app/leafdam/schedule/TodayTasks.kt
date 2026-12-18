package app.leafdam.schedule

import app.leafdam.data.Plant
import app.leafdam.data.WateringSchedule

/** One open watering in today's list: [plant] is due ([DueStatus.DUE_TODAY]) or overdue. */
data class TodayTask(val plant: Plant, val schedule: WateringSchedule, val status: DueStatus)

/**
 * Today's list for [todayEpochDay] (epochDayAt(now, current zone), WD-1): every plant whose open
 * watering is due today or overdue (WR-7, WD-6), at most once per plant (WR-8), oldest due date
 * first. Plants without a schedule and upcoming waterings are left out. Pure: changes nothing.
 */
fun todayTasks(plants: List<Plant>, schedules: List<WateringSchedule>, todayEpochDay: Long): List<TodayTask> {
    val byPlant = schedules.associateBy { it.plantId }
    return plants
        .mapNotNull { plant ->
            val schedule = byPlant[plant.id] ?: return@mapNotNull null
            if (!schedule.isInTodayList(todayEpochDay)) return@mapNotNull null
            TodayTask(plant, schedule, schedule.dueStatus(todayEpochDay))
        }
        .sortedWith(compareBy({ it.schedule.nextDueEpochDay }, { it.plant.id }))
}
