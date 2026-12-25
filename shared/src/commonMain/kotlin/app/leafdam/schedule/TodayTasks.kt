package app.leafdam.schedule

import app.leafdam.data.CareSchedule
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

/** One open fertilizing or repotting in today's list. */
data class CareTask(val plant: Plant, val schedule: CareSchedule, val status: DueStatus)

/**
 * The fertilizing and repotting part of today's list, by the same rules as [todayTasks]: due today
 * or overdue (an overdue one stays until done, WD-6), at most once per plant and type, oldest due
 * date first, then plant, then type. Schedules of plants not in [plants] are left out. Pure.
 */
fun todayCareTasks(plants: List<Plant>, schedules: List<CareSchedule>, todayEpochDay: Long): List<CareTask> {
    val byId = plants.associateBy { it.id }
    return schedules
        .mapNotNull { schedule ->
            val plant = byId[schedule.plantId] ?: return@mapNotNull null
            val status = schedule.dueStatus(todayEpochDay)
            if (status == DueStatus.UPCOMING) null else CareTask(plant, schedule, status)
        }
        .sortedWith(compareBy({ it.schedule.nextDueEpochDay }, { it.plant.id }, { it.schedule.type.ordinal }))
}

/** The next open care of [plant] of one [kind], due on [dueEpochDay], a day after today. */
data class UpcomingCare(val plant: Plant, val kind: ScheduleKind, val dueEpochDay: Long)

const val UPCOMING_DAYS = 7

/**
 * What comes after [todayTasks] and [todayCareTasks]: the care due in the next [UPCOMING_DAYS] days,
 * soonest first, then by plant and kind. When those days are free it is the care of the first day
 * that is not, so only plants without a coming schedule give an empty list. Pure.
 */
fun upcomingCare(
    plants: List<Plant>,
    schedules: List<WateringSchedule>,
    careSchedules: List<CareSchedule>,
    todayEpochDay: Long,
): List<UpcomingCare> {
    val byId = plants.associateBy { it.id }
    fun coming(plantId: Long, kind: ScheduleKind, due: Long): UpcomingCare? =
        byId[plantId]?.takeIf { due > todayEpochDay }?.let { UpcomingCare(it, kind, due) }
    val all = schedules.mapNotNull { coming(it.plantId, ScheduleKind.WATERING, it.nextDueEpochDay) } +
        careSchedules.mapNotNull { care -> coming(care.plantId, ScheduleKind.entries.first { it.careType == care.type }, care.nextDueEpochDay) }
    val last = maxOf(todayEpochDay + UPCOMING_DAYS, all.minOfOrNull { it.dueEpochDay } ?: todayEpochDay)
    return all.filter { it.dueEpochDay <= last }
        .sortedWith(compareBy({ it.dueEpochDay }, { it.plant.id }, { it.kind.ordinal }))
}
