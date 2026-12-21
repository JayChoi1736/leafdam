package app.leafdam.schedule

import app.leafdam.data.CareCompletion
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringSchedule
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number

// Rules: docs/care-suggestions.md (CS-1~CS-5). Nothing here is stored or sent; approval is
// app.leafdam.data.approveSuggestion.

/** What the user says the soil is like right now. Never stored. */
enum class SoilState { DRY, MOIST, WET, COMPACTED }

enum class Season { SPRING, SUMMER, AUTUMN, WINTER }

/** Season of the calendar date [epochDay] by its month: 3-5 spring, 6-8 summer, 9-11 autumn, 12-2 winter (northern hemisphere). */
fun seasonOf(epochDay: Long): Season = when (LocalDate.fromEpochDays(epochDay).month.number) {
    in 3..5 -> Season.SPRING
    in 6..8 -> Season.SUMMER
    in 9..11 -> Season.AUTUMN
    else -> Season.WINTER
}

/** Which schedule of a plant a suggestion changes. [maxIntervalDays] is the longest interval it may get. */
enum class ScheduleKind(val careType: CareType?, val maxIntervalDays: Int) {
    WATERING(null, 365),
    FERTILIZING(CareType.FERTILIZING, CareType.FERTILIZING.maxIntervalDays),
    REPOTTING(CareType.REPOTTING, CareType.REPOTTING.maxIntervalDays),
}

/** Why a suggestion was made: the rule (docs/care-suggestions.md) and the numbers its sentence shows. */
sealed interface SuggestionBasis {
    /** "CS-1" .. "CS-5". */
    val rule: String

    /** CS-1: the soil is still wet on or after the due day. */
    data class SoilStillWet(val season: Season) : SuggestionBasis {
        override val rule get() = "CS-1"
    }

    /** CS-2: the soil is dry [daysUntilDue] days (two or more) before the due day. */
    data class SoilDryEarly(val daysUntilDue: Long, val season: Season) : SuggestionBasis {
        override val rule get() = "CS-2"
    }

    /** CS-3. [gaps]: the two gaps in days, older first. [longerBy]: max(2, ceil(n/4)). */
    data class LateCompletions(val gaps: List<Long>, val longerBy: Int) : SuggestionBasis {
        override val rule get() = "CS-3"
    }

    /** CS-4: fertilizing in winter with an interval under 60 days. */
    data object WinterFertilizing : SuggestionBasis {
        override val rule get() = "CS-4"
    }

    /** CS-5: compacted soil before the due day of repotting. */
    data object CompactedSoil : SuggestionBasis {
        override val rule get() = "CS-5"
    }
}

/** Change [kind]'s schedule from ([fromIntervalDays], [fromNextDueEpochDay]) to ([intervalDays], [nextDueEpochDay]). */
data class CycleSuggestion(
    val kind: ScheduleKind,
    val basis: SuggestionBasis,
    val fromIntervalDays: Int,
    val fromNextDueEpochDay: Long,
    val intervalDays: Int,
    val nextDueEpochDay: Long,
)

private const val WINTER_FERTILIZING_DAYS = 60

/** The interval a rule asks for and why. */
private class Proposal(val basis: SuggestionBasis, val intervalDays: Int)

/** A completion that fixed its due date: made on [epochDay] (WD-2) at [occurredAtMillis], it set the next due date to [dueAfter]. */
private class Done(val epochDay: Long, val occurredAtMillis: Long, val dueAfter: Long)

private fun ceilDiv(n: Int, by: Int): Int = (n + by - 1) / by

/**
 * The suggestions for one plant, at most one per kind, in [ScheduleKind] order. Pure.
 * [wateringHistory] and [careHistory] in any order, canceled ones included (the function filters).
 * A kind without a schedule gets none. Per kind the first rule whose condition holds decides; if
 * its interval equals the current one there is no suggestion.
 */
fun cycleSuggestions(
    todayEpochDay: Long,
    soil: SoilState,
    watering: WateringSchedule?,
    wateringHistory: List<WateringEvent>,
    careSchedules: Collection<CareSchedule>,
    careHistory: List<CareCompletion>,
): List<CycleSuggestion> {
    val season = seasonOf(todayEpochDay)
    val suggestions = mutableListOf<CycleSuggestion?>()
    if (watering != null) {
        val done = wateringHistory.mapNotNull { event ->
            val day = (event.recordedDate as? RecordedDate.Fixed)?.epochDay
            val dueAfter = event.dueAfterEpochDay
            if (event.kind != WateringEventKind.COMPLETED || event.isCanceled || day == null || dueAfter == null) return@mapNotNull null
            if (event.closedDueEpochDay == null) return@mapNotNull null
            Done(day, event.occurredAtEpochMillis, dueAfter)
        }
        suggestions += decide(
            ScheduleKind.WATERING, watering.intervalDays, watering.nextDueEpochDay, todayEpochDay,
            wateringSoilRule(soil, season, watering, todayEpochDay), done,
        )
    }
    for (kind in listOf(ScheduleKind.FERTILIZING, ScheduleKind.REPOTTING)) {
        val type = checkNotNull(kind.careType)
        val schedule = careSchedules.firstOrNull { it.type == type } ?: continue
        val done = careHistory
            .filter { it.type == type && !it.isCanceled }
            .map { Done(it.recordedDate.epochDay, it.occurredAtEpochMillis, it.dueAfterEpochDay) }
        val soilRule = when (type) {
            CareType.FERTILIZING -> fertilizingRule(season, schedule)
            CareType.REPOTTING -> repottingRule(soil, schedule, todayEpochDay)
        }
        suggestions += decide(kind, schedule.intervalDays, schedule.nextDueEpochDay, todayEpochDay, soilRule, done)
    }
    return suggestions.filterNotNull()
}

/** CS-1 and CS-2. */
private fun wateringSoilRule(soil: SoilState, season: Season, schedule: WateringSchedule, today: Long): Proposal? {
    val n = schedule.intervalDays
    val due = schedule.nextDueEpochDay
    return when {
        soil == SoilState.WET && due <= today -> {
            val longer = if (season == Season.WINTER) ceilDiv(n, 3) else ceilDiv(n, 4)
            Proposal(SuggestionBasis.SoilStillWet(season), minOf(n + longer, ScheduleKind.WATERING.maxIntervalDays))
        }
        soil == SoilState.DRY && due >= today + 2 -> {
            val shorter = if (season == Season.SUMMER) ceilDiv(n, 3) else ceilDiv(n, 4)
            Proposal(SuggestionBasis.SoilDryEarly(due - today, season), maxOf(n - shorter, 1))
        }
        else -> null
    }
}

/** CS-4. */
private fun fertilizingRule(season: Season, schedule: CareSchedule): Proposal? =
    if (season == Season.WINTER && schedule.intervalDays < WINTER_FERTILIZING_DAYS) {
        Proposal(SuggestionBasis.WinterFertilizing, WINTER_FERTILIZING_DAYS)
    } else {
        null
    }

/** CS-5. */
private fun repottingRule(soil: SoilState, schedule: CareSchedule, today: Long): Proposal? =
    if (soil == SoilState.COMPACTED && schedule.nextDueEpochDay > today) {
        Proposal(SuggestionBasis.CompactedSoil, maxOf(schedule.intervalDays - ceilDiv(schedule.intervalDays, 4), 1))
    } else {
        null
    }

/**
 * CS-3 over the latest three distinct completion days (the latest completion of a day sets its due
 * date): all three set their due date with interval [n], and both gaps are at least n + max(2, ceil(n/4)).
 * The proposal is the shorter gap, at most [maxIntervalDays].
 */
private fun lateCompletions(done: List<Done>, n: Int, maxIntervalDays: Int): Proposal? {
    val latest = done
        .groupBy { it.epochDay }
        .map { (_, ofDay) -> ofDay.maxBy { it.occurredAtMillis } }
        .sortedBy { it.epochDay }
        .takeLast(3)
    if (latest.size < 3 || latest.any { it.dueAfter - it.epochDay != n.toLong() }) return null
    val longerBy = maxOf(2, ceilDiv(n, 4))
    val gaps = listOf(latest[1].epochDay - latest[0].epochDay, latest[2].epochDay - latest[1].epochDay)
    if (gaps.any { it < n + longerBy }) return null
    return Proposal(SuggestionBasis.LateCompletions(gaps, longerBy), minOf(gaps.min(), maxIntervalDays.toLong()).toInt())
}

/**
 * The suggestion for one schedule: the soil/season rule if its condition holds, else CS-3. The
 * due date moves with the interval; a shortening (only made while the due date is ahead) never
 * puts it before today.
 */
private fun decide(kind: ScheduleKind, n: Int, due: Long, today: Long, soilRule: Proposal?, done: List<Done>): CycleSuggestion? {
    val proposal = soilRule ?: lateCompletions(done, n, kind.maxIntervalDays) ?: return null
    if (proposal.intervalDays == n) return null
    val delta = proposal.intervalDays - n
    val next = if (delta < 0) maxOf(due + delta, today) else due + delta
    return CycleSuggestion(kind, proposal.basis, n, due, proposal.intervalDays, next)
}
