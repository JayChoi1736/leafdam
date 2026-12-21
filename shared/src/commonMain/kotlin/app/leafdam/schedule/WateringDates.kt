package app.leafdam.schedule

import app.leafdam.data.CareSchedule
import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringSchedule
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

// Rules: docs/watering-date-timezone-rules.md (WR-1~WR-9, decided WD-1~WD-7).
// WD-7 (recompute at once while a screen stays open) is app.leafdam.todayUpdates.

/**
 * Calendar date (epoch day) of [epochMillis] in [zone], using the zone's tz rules (WR-2, WR-3).
 * WD-1: pass the device's current zone, TimeZone.currentSystemDefault(). With the current time
 * this is "today"; with an event's time and the zone at recording it is that event's action day.
 */
fun epochDayAt(epochMillis: Long, zone: TimeZone): Long =
    Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(zone).date.toEpochDays()

/**
 * WD-2: the date to store with an event recorded at [epochMillis] while the device zone is
 * [zone] (pass TimeZone.currentSystemDefault() at the moment of recording). It equals the
 * event's action day and is never recomputed afterwards.
 */
fun recordedDateAt(epochMillis: Long, zone: TimeZone): RecordedDate.Fixed =
    RecordedDate.Fixed(epochDayAt(epochMillis, zone), zone.id)

/**
 * The date one history row shows. [isFixed] false means the date is not a fact and the screen
 * must say so (docs/watering-event-recorded-date.md).
 */
data class HistoryDay(val epochDay: Long, val isFixed: Boolean)

/**
 * WD-2 display date of this event. A fixed date shows as stored, whatever [currentZone] is.
 * A legacy event (zone at recording unknown) shows its instant's date in [currentZone], marked
 * not fixed: the same date the app showed before V5, never presented as the recorded date.
 */
fun WateringEvent.historyDay(currentZone: TimeZone): HistoryDay = when (val date = recordedDate) {
    is RecordedDate.Fixed -> HistoryDay(date.epochDay, isFixed = true)
    RecordedDate.Legacy -> HistoryDay(epochDayAt(occurredAtEpochMillis, currentZone), isFixed = false)
}

/** Where a schedule's open due date sits relative to today (WR-7). */
enum class DueStatus { UPCOMING, DUE_TODAY, OVERDUE }

/** WR-7. */
fun WateringSchedule.dueStatus(todayEpochDay: Long): DueStatus = dueStatusOf(nextDueEpochDay, todayEpochDay)

/** WR-7 for a fertilizing or repotting schedule, the same as for watering. */
fun CareSchedule.dueStatus(todayEpochDay: Long): DueStatus = dueStatusOf(nextDueEpochDay, todayEpochDay)

private fun dueStatusOf(nextDueEpochDay: Long, todayEpochDay: Long): DueStatus = when {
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

/** Next due date after closing this schedule's open watering as [kind] on [actionDayEpochDay] (WD-3, WD-4, WD-5). */
fun WateringSchedule.nextDueAfter(kind: WateringEventKind, actionDayEpochDay: Long): Long = when (kind) {
    WateringEventKind.COMPLETED -> nextDueAfterCompletion(actionDayEpochDay)
    WateringEventKind.SNOOZED -> nextDueAfterSnooze(actionDayEpochDay)
    WateringEventKind.SKIPPED -> nextDueAfterSkip(actionDayEpochDay)
}
