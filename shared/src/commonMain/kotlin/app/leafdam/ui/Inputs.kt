package app.leafdam.ui

import kotlinx.datetime.LocalDate

/** Longest interval and "days until next watering" the form accepts. */
const val MAX_SCHEDULE_DAYS = 365

const val ERROR_BLANK_NAME = "식물 이름을 입력해 주세요."
const val ERROR_INTERVAL = "물주기 주기는 1~${MAX_SCHEDULE_DAYS} 사이의 숫자(일)로 입력해 주세요."
const val ERROR_NEXT_IN = "다음 물주기는 0~${MAX_SCHEDULE_DAYS} 사이의 숫자(일 후)로 입력해 주세요. 0은 오늘입니다."

/** Plant form result: trimmed values ready to store, or the error to show on the name field. */
sealed interface PlantInput {
    data class Valid(val name: String, val location: String?) : PlantInput
    data object BlankName : PlantInput
}

/** Trims both fields. A blank name is an error; a blank location means "not given" (null). */
fun parsePlantInput(name: String, location: String): PlantInput {
    val trimmedName = name.trim()
    if (trimmedName.isEmpty()) return PlantInput.BlankName
    return PlantInput.Valid(trimmedName, location.trim().ifEmpty { null })
}

/**
 * Schedule form result. [daysUntilNext] null keeps the stored next due date; it is only allowed
 * when [parseScheduleInput] is told a schedule already exists.
 */
data class ScheduleInput(val intervalDays: Int, val daysUntilNext: Int?)

/** Either a valid [input] or per-field error messages. */
data class ScheduleInputResult(val input: ScheduleInput?, val intervalError: String?, val nextInError: String?)

/**
 * Validates the schedule form. [intervalText] must be a whole number 1..[MAX_SCHEDULE_DAYS].
 * [nextInText] is days from today to the next watering, 0..[MAX_SCHEDULE_DAYS] (0 = today); it
 * may be left blank only when [hasSchedule], meaning "keep the current next due date".
 */
fun parseScheduleInput(intervalText: String, nextInText: String, hasSchedule: Boolean): ScheduleInputResult {
    val interval = intervalText.trim().toIntOrNull()?.takeIf { it in 1..MAX_SCHEDULE_DAYS }
    val nextTrimmed = nextInText.trim()
    val nextIn = nextTrimmed.toIntOrNull()?.takeIf { it in 0..MAX_SCHEDULE_DAYS }
    val nextValid = nextIn != null || (nextTrimmed.isEmpty() && hasSchedule)
    val intervalError = if (interval == null) ERROR_INTERVAL else null
    val nextError = if (nextValid) null else ERROR_NEXT_IN
    val input = if (interval != null && nextValid) ScheduleInput(interval, nextIn) else null
    return ScheduleInputResult(input, intervalError, nextError)
}

/** "2027-01-12" for epoch day 20830. */
fun formatEpochDay(epochDay: Long): String = LocalDate.fromEpochDays(epochDay).toString()

/** How the next due date reads relative to today: 오늘, 내일, N일 후, N일 지남. */
fun relativeDueLabel(nextDueEpochDay: Long, todayEpochDay: Long): String {
    val diff = nextDueEpochDay - todayEpochDay
    return when {
        diff == 0L -> "오늘"
        diff == 1L -> "내일"
        diff > 1L -> "${diff}일 후"
        else -> "${-diff}일 지남"
    }
}
