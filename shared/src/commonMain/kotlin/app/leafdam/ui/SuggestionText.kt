package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.Season
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.SuggestionBasis

// Texts of docs/care-suggestions.md.

const val SUGGESTION_INTRO = "흙 상태를 골라 주세요. 계절과 최근 관리 간격을 함께 살펴 주기를 제안해요. 승인하기 전에는 일정이 바뀌지 않아요."
const val SUGGESTIONS_NONE = "바꿀 주기가 없어요."
const val SUGGESTIONS_NO_SCHEDULE = "식물 상세에서 물주기·비료·분갈이 일정을 먼저 설정해 주세요."

/** What the screens call the schedule [kind] changes. */
fun scheduleKindLabel(kind: ScheduleKind): String = when (kind) {
    ScheduleKind.WATERING -> "물주기"
    ScheduleKind.FERTILIZING -> "비료"
    ScheduleKind.REPOTTING -> "분갈이"
}

/** The soil state button's label. */
fun soilLabel(soil: SoilState): String = when (soil) {
    SoilState.DRY -> "말라 있음"
    SoilState.MOIST -> "촉촉함"
    SoilState.WET -> "축축함"
    SoilState.COMPACTED -> "굳어서 물이 잘 안 빠짐"
}

fun seasonLabel(season: Season): String = when (season) {
    Season.SPRING -> "봄"
    Season.SUMMER -> "여름"
    Season.AUTUMN -> "가을"
    Season.WINTER -> "겨울"
}

/** The picked soil and today's season, shown above the suggestions. */
fun suggestionCondition(soil: SoilState, season: Season): String = "흙 상태: ${soilLabel(soil)} · 계절: ${seasonLabel(season)}"

/** What the suggestion changes: the interval and the next due date, before and after. */
fun suggestionChange(s: CycleSuggestion, today: Today): String {
    val label = scheduleKindLabel(s.kind)
    return "$label 주기 ${s.fromIntervalDays}일 → ${s.intervalDays}일 · " +
        "다음 $label ${dateText(s.fromNextDueEpochDay, today.epochDay)} → ${dateText(s.nextDueEpochDay, today.epochDay)}"
}

/** The sentence that says why, from the rule and the numbers it used. */
fun suggestionReason(s: CycleSuggestion): String = when (val basis = s.basis) {
    is SuggestionBasis.SoilStillWet -> if (basis.season == Season.WINTER) {
        "물 줄 날이 됐는데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 더디게 말라 주기를 1/3만큼 늘려요."
    } else {
        "물 줄 날이 됐는데 흙이 아직 축축해요. 흙이 마르는 것보다 주기가 짧다는 뜻이라 주기를 1/4만큼 늘려요."
    }
    is SuggestionBasis.SoilDryEarly -> if (basis.season == Season.SUMMER) {
        "다음 물주기까지 ${basis.daysUntilDue}일 남았는데 흙이 벌써 말랐어요. 여름(6~8월)에는 흙이 빨리 말라 주기를 1/3만큼 줄여요."
    } else {
        "다음 물주기까지 ${basis.daysUntilDue}일 남았는데 흙이 벌써 말랐어요. 흙이 마르는 것보다 주기가 길다는 뜻이라 주기를 1/4만큼 줄여요."
    }
    is SuggestionBasis.LateCompletions ->
        "최근 ${scheduleKindLabel(s.kind)} 완료 3번의 간격이 ${basis.gaps[0]}일, ${basis.gaps[1]}일로 " +
            "두 번 모두 주기 ${s.fromIntervalDays}일보다 ${basis.longerBy}일 이상 길었어요. " +
            "실제로 하는 간격에 맞춰 주기를 ${s.intervalDays}일로 늘려요."
    SuggestionBasis.WinterFertilizing ->
        "겨울(12~2월)에는 식물이 거의 자라지 않아 비료를 덜 줘요. 주기가 ${s.intervalDays}일보다 짧아 ${s.intervalDays}일로 늘려요. " +
            "봄이 되면 비료 일정 수정에서 다시 줄일 수 있어요."
    SuggestionBasis.CompactedSoil ->
        "흙이 굳어 물이 잘 빠지지 않으면 분갈이할 때가 가까워졌다는 신호예요. 주기를 1/4만큼 줄여 다음 분갈이를 앞당겨요."
}

/** Shown after the user approved [s] and it was applied. */
fun suggestionApprovedMessage(s: CycleSuggestion, today: Today): String {
    val label = scheduleKindLabel(s.kind)
    return "$label 주기를 ${s.intervalDays}일로 바꿨어요. 다음 $label ${dateText(s.nextDueEpochDay, today.epochDay)}."
}

/** Shown after the user rejected the suggestion for [kind]; nothing was saved. */
fun suggestionRejectedMessage(kind: ScheduleKind): String = "제안을 거절했어요. ${scheduleKindLabel(kind)} 일정은 그대로예요."

/** Shown when the [kind] schedule changed after the suggestion was computed, so it was not applied. */
fun suggestionStaleMessage(kind: ScheduleKind): String = "그 사이 ${scheduleKindLabel(kind)} 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요."
