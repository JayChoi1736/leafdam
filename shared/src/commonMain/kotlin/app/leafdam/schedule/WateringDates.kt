package app.leafdam.schedule

import app.leafdam.data.WateringSchedule
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

// Rules: docs/watering-date-timezone-rules.md (WR-1~WR-9, decided WD-1, WD-3~WD-6).
// When to recompute while a screen stays open (WD-7) is not decided and is left to callers.

/**
 * Calendar date (epoch day) of [epochMillis] in [zone], using the zone's tz rules (WR-2, WR-3).
 * WD-1: pass the device's current zone, TimeZone.currentSystemDefault(). With the current time
 * this is "today"; with an event's time and the zone at recording it is that event's action day.
 */
fun epochDayAt(epochMillis: Long, zone: TimeZone): Long =
    Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(zone).date.toEpochDays()

/** Where a schedule's open due date sits relative to today (WR-7). */
enum class DueStatus { UPCOMING, DUE_TODAY, OVERDUE }

/** WR-7. */
fun WateringSchedule.dueStatus(todayEpochDay: Long): DueStatus = when {
    nextDueEpochDay > todayEpochDay -> DueStatus.UPCOMING
    nextDueEpochDay == todayEpochDay -> DueStatus.DUE_TODAY
    else -> DueStatus.OVERDUE
}

/** Whether the open watering belongs in today's list. WD-6: an overdue one stays until closed. */
fun WateringSchedule.isInTodayList(todayEpochDay: Long): Boolean =
    dueStatus(todayEpochDay) != DueStatus.UPCOMING

/**
 * Next due date after completing this schedule's open watering on [completionDayEpochDay]
 * (the action day). WD-3: action day + interval, counted in calendar days (WR-1).
 */
fun WateringSchedule.nextDueAfterCompletion(completionDayEpochDay: Long): Long =
    completionDayEpochDay + intervalDays

/** Next due date after snoozing on [snoozeDayEpochDay] (the action day). WD-4: action day + 1. */
fun nextDueAfterSnooze(snoozeDayEpochDay: Long): Long = snoozeDayEpochDay + 1

/**
 * Next due date after skipping on [skipDayEpochDay] (the action day). WD-5: keep the rhythm of the
 * open due date, then advance by whole intervals to the first date after the action day.
 */
fun WateringSchedule.nextDueAfterSkip(skipDayEpochDay: Long): Long {
    val next = nextDueEpochDay + intervalDays
    if (next > skipDayEpochDay) return next
    return next + ((skipDayEpochDay - next) / intervalDays + 1) * intervalDays
}
