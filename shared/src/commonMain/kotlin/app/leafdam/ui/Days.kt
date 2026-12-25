package app.leafdam.ui

import app.leafdam.data.CareType
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.monthsUntil
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.yearMonth

private const val WEEKDAYS = "월화수목금토일"

/** [inYears]: whole years are called years, as nobody thinks of repotting in 730 days. */
data class IntervalChoices(val label: String, val presets: List<Int>, val maxDays: Int, val inYears: Boolean = false)

val WATERING_INTERVALS = IntervalChoices("물주기", listOf(7, 14, 30), MAX_SCHEDULE_DAYS)

fun careIntervals(type: CareType): IntervalChoices = when (type) {
    CareType.FERTILIZING -> IntervalChoices(careLabel(type), listOf(14, 30, 60), type.maxIntervalDays)
    CareType.REPOTTING -> IntervalChoices(careLabel(type), listOf(180, 365, 730), type.maxIntervalDays, inYears = true)
}

private const val YEAR_DAYS = 365

private fun wholeYears(days: Int, inYears: Boolean): Int? = (days / YEAR_DAYS).takeIf { inYears && days > 0 && days % YEAR_DAYS == 0 }

/** "7일"; with [inYears] a whole number of years is "2년". */
fun intervalName(days: Int, inYears: Boolean): String = wholeYears(days, inYears)?.let { "${it}년" } ?: "${days}일"

val CALENDAR_WEEKDAYS = listOf("일", "월", "화", "수", "목", "금", "토")

/** "1월 12일"; with the year when it is not the year of [todayEpochDay]: "2028년 1월 12일". */
fun dateText(epochDay: Long, todayEpochDay: Long): String {
    val date = LocalDate.fromEpochDays(epochDay)
    val year = if (date.year == LocalDate.fromEpochDays(todayEpochDay).year) "" else "${date.year}년 "
    return "$year${date.month.number}월 ${date.day}일"
}

/** [dateText] with the weekday: "1월 12일 (화)". */
fun dayLabel(epochDay: Long, todayEpochDay: Long): String = "${dateText(epochDay, todayEpochDay)} (${weekday(epochDay)})"

/** [dayLabel] as it is read aloud: "1월 12일 화요일". */
fun spokenDay(epochDay: Long, todayEpochDay: Long): String =
    "${dateText(epochDay, todayEpochDay)} ${weekday(epochDay)}요일"

private fun weekday(epochDay: Long) = WEEKDAYS[LocalDate.fromEpochDays(epochDay).dayOfWeek.isoDayNumber - 1]

/** A due day as seen from today: 오늘, 내일, 3일 뒤, 2일 지남. */
fun dueLabel(dueEpochDay: Long, todayEpochDay: Long): String = when (val days = dueEpochDay - todayEpochDay) {
    0L -> "오늘"
    1L -> "내일"
    else -> if (days > 0) "${days}일 뒤" else "${-days}일 지남"
}

/** A day something was recorded on, as seen from today: 오늘, 어제, 5일 전. */
fun pastDayLabel(epochDay: Long, todayEpochDay: Long): String = when (val days = todayEpochDay - epochDay) {
    0L -> "오늘"
    1L -> "어제"
    else -> if (days > 0) "${days}일 전" else dueLabel(epochDay, todayEpochDay)
}

data class DayRange(val first: Long, val last: Long) {
    operator fun contains(epochDay: Long): Boolean = epochDay in first..last
}

fun nextCareDays(todayEpochDay: Long, maxDays: Int) = DayRange(todayEpochDay, todayEpochDay + maxDays)

fun growthDays(todayEpochDay: Long) = DayRange(LocalDate(1, 1, 1).toEpochDays(), todayEpochDay)

/** Why some days of a calendar cannot be picked. */
fun rangeHint(range: DayRange, todayEpochDay: Long): String? = when (todayEpochDay) {
    range.first -> "오늘부터 날짜를 고를 수 있어요"
    range.last -> "오늘까지 날짜를 고를 수 있어요"
    else -> null
}

data class QuickDay(val label: String, val epochDay: Long)

fun nextCareQuickDays(todayEpochDay: Long) =
    listOf(QuickDay("오늘", todayEpochDay), QuickDay("내일", todayEpochDay + 1), QuickDay("일주일 뒤", todayEpochDay + 7))

fun growthQuickDays(todayEpochDay: Long) =
    listOf(QuickDay("오늘", todayEpochDay), QuickDay("어제", todayEpochDay - 1), QuickDay("일주일 전", todayEpochDay - 7))

/**
 * The months a calendar turns through: every month with a day in [range], and the month of [shown]
 * (the day it opens on) even when that day can no longer be picked, such as an overdue care.
 */
class CalendarMonths(range: DayRange, shown: Long) {
    private val first = monthOf(minOf(range.first, shown))
    private val last = monthOf(maxOf(range.last, shown))
    val count: Int = first.monthsUntil(last) + 1
    val years: IntRange = first.year..last.year

    operator fun get(page: Int): YearMonth = first.plus(page, DateTimeUnit.MONTH)

    fun pageOf(epochDay: Long): Int = pageOf(monthOf(epochDay))

    /** The page of the same month in [year], or of the closest month that year has here. */
    fun pageInYear(page: Int, year: Int): Int = pageOf(YearMonth(year, this[page].month))

    private fun pageOf(month: YearMonth): Int = first.monthsUntil(month).coerceIn(0, count - 1)

    private fun monthOf(epochDay: Long) = LocalDate.fromEpochDays(epochDay).yearMonth
}

/** The empty places before the first of the month in a week that starts on Sunday. */
fun YearMonth.blanksBeforeFirstDay(): Int = firstDay.dayOfWeek.isoDayNumber % 7

/** What an interval and a next day mean together: "7일마다 · 다음은 1월 12일 (화)"; [inYears] "2년(730일)마다". */
fun intervalSummary(intervalDays: Int?, nextDueEpochDay: Long?, todayEpochDay: Long, inYears: Boolean = false): String {
    if (intervalDays == null) return "주기를 골라 주세요."
    val every = (wholeYears(intervalDays, inYears)?.let { "${it}년(${intervalDays}일)" } ?: "${intervalDays}일") + "마다"
    return if (nextDueEpochDay == null) every else "$every · 다음은 ${dayLabel(nextDueEpochDay, todayEpochDay)}"
}
