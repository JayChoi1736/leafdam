package app.leafdam.ui

import app.leafdam.data.Plant

/** Longest watering interval, and the farthest next watering the form accepts. */
const val MAX_SCHEDULE_DAYS = 365

const val ERROR_BLANK_NAME = "식물 이름을 입력해 주세요."
const val ERROR_INTERVAL = "주기를 골라 주세요."
const val ERROR_NEXT_DAY = "다음 날짜를 골라 주세요."

const val ERROR_NEXT_DAY_RANGE = "달력에서 날짜를 다시 골라 주세요."
const val MESSAGE_PLANT_ADDED = "식물을 추가했어요."
const val MESSAGE_PLANT_ADDED_WITHOUT_PHOTO = "식물을 추가했어요. 사진은 저장하지 못했으니 성장 기록에서 다시 골라 주세요."

/** Plant form result: trimmed values ready to store, or the error to show on the name field. */
sealed interface PlantInput {
    data class Valid(val name: String, val location: String?) : PlantInput
    data object BlankName : PlantInput
}

/** What is wrong with a plant's name, or null when it can be stored. */
fun nameProblem(name: String): String? = if (name.isBlank()) ERROR_BLANK_NAME else null

/** Trims both fields. A blank name is an error; a blank location means "not given" (null). */
fun parsePlantInput(name: String, location: String): PlantInput {
    if (nameProblem(name) != null) return PlantInput.BlankName
    return PlantInput.Valid(name.trim(), location.trim().ifEmpty { null })
}

private const val OFFERED_PLACES = 3

/**
 * The places to offer for a plant, each once: those of the plants in [recentPlantIds] first
 * (app.leafdam.RecentPlaces), then the others', the last one added first.
 */
fun knownPlaces(plants: List<Plant>, recentPlantIds: List<Long>): List<String> {
    val byId = plants.associateBy { it.id }
    return (recentPlantIds.mapNotNull(byId::get) + plants.asReversed()).mapNotNull { it.location }.distinct().take(OFFERED_PLACES)
}

data class ScheduleInput(val intervalDays: Int, val nextDueEpochDay: Long)

/** Either a valid [input] or per-field error messages. */
data class ScheduleInputResult(val input: ScheduleInput?, val intervalError: String?, val nextDayError: String?)

/**
 * Checks the schedule form at the moment of saving. The interval must be 1..[maxDays] days and the
 * next day one of [nextCareDays] as seen from [todayEpochDay]. The day the schedule already has
 * ([savedNextDueEpochDay]) may always stay, even when it is overdue.
 */
fun checkSchedule(
    intervalDays: Int?,
    nextDueEpochDay: Long?,
    savedNextDueEpochDay: Long?,
    todayEpochDay: Long,
    maxDays: Int = MAX_SCHEDULE_DAYS,
): ScheduleInputResult {
    val interval = intervalDays?.takeIf { it in 1..maxDays }
    val nextDue = nextDueEpochDay?.takeIf { it == savedNextDueEpochDay || it in nextCareDays(todayEpochDay, maxDays) }
    return ScheduleInputResult(
        input = if (interval != null && nextDue != null) ScheduleInput(interval, nextDue) else null,
        intervalError = if (interval == null) ERROR_INTERVAL else null,
        nextDayError = when {
            nextDueEpochDay == null -> ERROR_NEXT_DAY
            nextDue == null -> ERROR_NEXT_DAY_RANGE
            else -> null
        },
    )
}
