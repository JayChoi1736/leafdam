package app.leafdam.data

import app.leafdam.schedule.CycleSuggestion

/**
 * The user approved [suggestion] for plant [plantId]: applies it through [watering] or [care] only
 * while that schedule is still the one the suggestion was computed from. False: nothing changed.
 * A rejected suggestion calls nothing.
 */
suspend fun approveSuggestion(
    plantId: Long,
    suggestion: CycleSuggestion,
    watering: WateringScheduleRepository,
    care: CareRepository,
): Boolean {
    val type = suggestion.kind.careType
    return if (type == null) {
        watering.replace(
            WateringSchedule(plantId, suggestion.fromIntervalDays, suggestion.fromNextDueEpochDay),
            WateringSchedule(plantId, suggestion.intervalDays, suggestion.nextDueEpochDay),
        )
    } else {
        care.replaceSchedule(
            CareSchedule(plantId, type, suggestion.fromIntervalDays, suggestion.fromNextDueEpochDay),
            CareSchedule(plantId, type, suggestion.intervalDays, suggestion.nextDueEpochDay),
        )
    }
}
