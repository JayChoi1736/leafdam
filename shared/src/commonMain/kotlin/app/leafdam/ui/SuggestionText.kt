package app.leafdam.ui

import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.Season
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.SuggestionBasis

// Texts of docs/care-suggestions.md.

const val SUGGESTION_INTRO = "계절과 최근에 돌본 날짜도 함께 살펴요. 제안을 적용하기 전에는 일정이 바뀌지 않아요."

/** What the screens call the schedule [kind] changes. */
fun scheduleKindLabel(kind: ScheduleKind): String = when (kind) {
    ScheduleKind.WATERING -> "물주기"
    ScheduleKind.FERTILIZING -> "비료"
    ScheduleKind.REPOTTING -> "분갈이"
}

/** The soil state chip's label; it also ends the sentence "흙이 …". */
fun soilLabel(soil: SoilState): String = when (soil) {
    SoilState.DRY -> "말라 있어요"
    SoilState.MOIST -> "촉촉해요"
    SoilState.WET -> "축축해요"
    SoilState.COMPACTED -> "굳어서 물이 잘 안 빠져요"
}

fun seasonLabel(season: Season): String = when (season) {
    Season.SPRING -> "봄"
    Season.SUMMER -> "여름"
    Season.AUTUMN -> "가을"
    Season.WINTER -> "겨울"
}

/** What the suggestions were made for: "흙이 축축해요 · 겨울". */
fun suggestionCondition(soil: SoilState, season: Season): String = "흙이 ${soilLabel(soil)} · ${seasonLabel(season)}"

/** Something that changes, as it is drawn and as a screen reader says it, which skips the arrow. */
class Change(from: String, to: String) {
    val drawn = "$from → $to"
    val spoken = "이전 $from, 변경 후 $to"
}

private fun intervalOf(kind: ScheduleKind, days: Int) = intervalName(days, inYears = kind == ScheduleKind.REPOTTING)

/** "7일마다", for repotting also "2년마다". */
fun every(kind: ScheduleKind, intervalDays: Int): String = "${intervalOf(kind, intervalDays)}마다"

/** The interval [s] leads to, as in "10일로 늘려 보세요" and "3년으로 늘려 보세요". */
private fun toInterval(s: CycleSuggestion): String = intervalOf(s.kind, s.intervalDays).let { it + if (it.endsWith("년")) "으로" else "로" }

fun intervalChange(s: CycleSuggestion): Change = Change(every(s.kind, s.fromIntervalDays), every(s.kind, s.intervalDays))

fun nextDueChange(s: CycleSuggestion, todayEpochDay: Long): Change =
    Change(dayLabel(s.fromNextDueEpochDay, todayEpochDay), dayLabel(s.nextDueEpochDay, todayEpochDay))

/** The sentence that says why, from the rule and the numbers it used. */
fun suggestionReason(s: CycleSuggestion): String = when (val basis = s.basis) {
    is SuggestionBasis.SoilStillWet -> if (basis.season == Season.WINTER) {
        "물 줄 날인데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 천천히 말라 물 주는 간격을 3분의 1 늘려 보세요."
    } else {
        "물 줄 날인데 흙이 아직 축축해요. 흙이 마를 시간을 더 주도록 물 주는 간격을 4분의 1 늘려 보세요."
    }
    is SuggestionBasis.SoilDryEarly -> if (basis.season == Season.SUMMER) {
        "${basis.daysUntilDue}일 뒤가 물 줄 날인데 흙이 벌써 말랐어요. 여름(6~8월)에는 흙이 빨리 말라 물 주는 간격을 3분의 1 줄여 보세요."
    } else {
        "${basis.daysUntilDue}일 뒤가 물 줄 날인데 흙이 벌써 말랐어요. 물 주는 간격을 4분의 1 줄여 보세요."
    }
    is SuggestionBasis.LateCompletions ->
        "최근 ${scheduleKindLabel(s.kind)} 기록 세 번 사이의 간격은 ${basis.gaps[0]}일과 ${basis.gaps[1]}일이었어요. " +
            "둘 다 정해 둔 ${s.fromIntervalDays}일보다 ${basis.longerBy}일 이상 길어요. " +
            "실제로 돌보는 간격에 맞춰 ${toInterval(s)} 늘려 보세요."
    SuggestionBasis.WinterFertilizing ->
        "겨울(12~2월)에는 식물이 천천히 자라요. 지금보다 비료를 덜 주도록 간격을 ${s.intervalDays}일로 늘려 보세요. " +
            "봄이 되면 비료 일정에서 다시 줄일 수 있어요."
    SuggestionBasis.CompactedSoil ->
        "흙이 굳고 물이 잘 안 빠지면 분갈이할 때가 가까워졌다는 뜻이에요. 간격을 4분의 1 줄여 다음 분갈이를 앞당겨 보세요."
}

/** Shown after [s] was applied. */
fun suggestionAppliedMessage(s: CycleSuggestion, todayEpochDay: Long): String =
    "${scheduleKindLabel(s.kind)} 간격을 ${toInterval(s)} 바꿨어요. 다음 예정일은 ${dateText(s.nextDueEpochDay, todayEpochDay)}이에요."

/** Shown after the user kept the [kind] schedule as it is; nothing was saved. */
fun suggestionKeptMessage(kind: ScheduleKind): String = "${scheduleKindLabel(kind)} 일정은 그대로 뒀어요."

/** The [kind] schedule changed after the suggestion was computed, so it was not applied. */
fun suggestionStaleTitle(kind: ScheduleKind): String = "${scheduleKindLabel(kind)} 일정이 먼저 바뀌었어요"

const val SUGGESTION_STALE = "제안은 적용하지 않았어요. 지금 일정을 확인해 주세요."

/** A schedule once every suggestion is answered, beside its name: "10일마다 · 1월 15일 (금)". */
fun scheduleNow(kind: ScheduleKind, intervalDays: Int, nextDueEpochDay: Long, todayEpochDay: Long): String =
    "${every(kind, intervalDays)} · ${dayLabel(nextDueEpochDay, todayEpochDay)}"
