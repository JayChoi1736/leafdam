package app.leafdam.schedule

import app.leafdam.data.WateringSchedule
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant

// Rules: docs/notifications.md (NP-1~NP-5, NP-8 decided for t_4b22c5f9; NP-6, NP-7 out of scope).

/** NP-2: every plant is reminded at 09:00 local time on its due date. No per-plant or user setting. */
val REMINDER_TIME: LocalTime = LocalTime(9, 0)

/** One watering occurrence (회차): plant [plantId] due on [dueEpochDay]. It gets at most one reminder (N-3, NP-8). */
data class Occurrence(val plantId: Long, val dueEpochDay: Long)

/** The occurrence this schedule has open now. Closing it (complete, snooze, skip) moves the due date, so a new occurrence. */
val WateringSchedule.openOccurrence: Occurrence get() = Occurrence(plantId, nextDueEpochDay)

/**
 * The instant of [time] on [epochDay] in [zone], as epoch millis (NP-4). A time skipped by a DST gap
 * moves forward by the gap (New York 2027-03-14 02:30 -> 03:30 EDT). A time that occurs twice in a DST
 * overlap resolves to its first occurrence, the earlier offset (New York 2027-11-07 01:30 EDT = 05:30 UTC).
 */
fun reminderInstant(epochDay: Long, zone: TimeZone, time: LocalTime = REMINDER_TIME): Long =
    LocalDateTime(LocalDate.fromEpochDays(epochDay), time).toInstant(zone).toEpochMilliseconds()

/**
 * When to show the reminder of [schedule]'s open occurrence, as epoch millis, or null for never.
 * [zone] is the device's current zone, so after a zone change the due date keeps its local 09:00 in the
 * new zone (WD-1, NP-4). [notified] holds occurrences already shown.
 *
 * - Already shown: null. Moving west and living the same local morning again does not repeat it (NP-8).
 * - Due date passed (overdue): null. No reminder on the next day or later (NP-3, NP-8). The today list
 *   still shows the overdue watering (WD-6); that is not a reminder.
 * - Due later: 09:00 on the due date.
 * - Due today: 09:00, or [nowMillis] once 09:00 has passed, so a reminder missed by reboot, late
 *   permission or an eastward zone change is shown once, late, within the same local date (NP-3).
 *
 * A result at or before [nowMillis] means "show it now".
 */
fun reminderTrigger(schedule: WateringSchedule, nowMillis: Long, zone: TimeZone, notified: Set<Occurrence>): Long? {
    if (schedule.openOccurrence in notified) return null
    val today = epochDayAt(nowMillis, zone)
    val due = schedule.nextDueEpochDay
    if (due < today) return null
    val at = reminderInstant(due, zone)
    return if (due == today) maxOf(at, nowMillis) else at
}
