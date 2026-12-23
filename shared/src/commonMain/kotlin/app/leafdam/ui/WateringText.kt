package app.leafdam.ui

import app.leafdam.data.CloseResult
import app.leafdam.data.EditResult
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.schedule.historyDay
import kotlinx.datetime.TimeZone

const val MESSAGE_ALREADY_CLOSED = "이미 기록된 회차예요. 목록을 새로 불러왔어요."
const val MESSAGE_NOT_DUE_YET = "아직 물 줄 날이 아니에요. 목록을 새로 불러왔어요."
const val MESSAGE_NO_SCHEDULE = "물주기 일정이 없어 기록하지 않았어요."
const val MESSAGE_SAVE_FAILED = "저장하지 못했어요. 다시 시도해 주세요."
const val MESSAGE_EDIT_REFUSED =
    "이 기록은 바꿀 수 없어요. 최근 기록만 정정·취소할 수 있고, 기록 이후 일정을 바꿨다면 정정·취소할 수 없어요."
const val LEGACY_DATE_NOTE = "날짜 미확정(이전 버전 기록)"

/** Button and history name of each kind. */
fun kindLabel(kind: WateringEventKind): String = when (kind) {
    WateringEventKind.COMPLETED -> "완료"
    WateringEventKind.SNOOZED -> "미루기"
    WateringEventKind.SKIPPED -> "건너뛰기"
}

private fun closedVerb(kind: WateringEventKind): String = when (kind) {
    WateringEventKind.COMPLETED -> "완료했어요"
    WateringEventKind.SNOOZED -> "미뤘어요"
    WateringEventKind.SKIPPED -> "건너뛰었어요"
}

/** Shown on the home screen after tapping 완료, 미루기 or 건너뛰기 for [plantName]. */
fun closeMessage(plantName: String, result: CloseResult): String = when (result) {
    is CloseResult.Closed ->
        "$plantName 물주기를 ${closedVerb(result.event.kind)}. 다음 물주기: ${formatEpochDay(result.nextDueEpochDay)}. " +
            "상세의 이력에서 정정하거나 취소할 수 있어요."
    CloseResult.AlreadyClosed -> MESSAGE_ALREADY_CLOSED
    CloseResult.NotDueYet -> MESSAGE_NOT_DUE_YET
    CloseResult.NoSchedule -> MESSAGE_NO_SCHEDULE
}

/**
 * One history row: date, kind and state. The date is the WD-2 recorded date; a legacy row says
 * its date is not fixed (docs/watering-event-recorded-date.md).
 */
fun historyLine(event: WateringEvent, currentZone: TimeZone): String = buildString {
    val day = event.historyDay(currentZone)
    append(formatEpochDay(day.epochDay))
    if (!day.isFixed) append(" ").append(LEGACY_DATE_NOTE)
    append(" · ").append(kindLabel(event.kind))
    if (event.correctedAtEpochMillis != null) append(" · 정정됨")
    if (event.isCanceled) append(" · 취소됨")
}

/** What the user picks on the correction screen. */
sealed interface EventEdit {
    data class ChangeKind(val kind: WateringEventKind) : EventEdit
    data object Cancel : EventEdit
}

/**
 * The question asked before applying [edit] to [event]. [currentDue] is the schedule's due date
 * now and [newDue] the one it will get.
 */
fun editConfirmation(event: WateringEvent, edit: EventEdit, currentDue: Long, newDue: Long): String {
    val change = "다음 물주기: ${formatEpochDay(currentDue)} → ${formatEpochDay(newDue)}"
    return when (edit) {
        is EventEdit.ChangeKind ->
            "'${kindLabel(event.kind)}' 기록을 '${kindLabel(edit.kind)}'로 정정할까요? 기록 날짜는 그대로예요. $change"
        EventEdit.Cancel ->
            "'${kindLabel(event.kind)}' 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 " +
                "${formatEpochDay(newDue)} 회차가 다시 열려요. $change"
    }
}

/** Shown after confirming an edit that did not apply. */
fun editMessage(result: EditResult): String? = when (result) {
    is EditResult.Done, EditResult.Unchanged -> null
    is EditResult.Refused -> MESSAGE_EDIT_REFUSED
}
