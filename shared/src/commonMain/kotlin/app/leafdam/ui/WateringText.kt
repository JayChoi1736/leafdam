package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.CloseResult
import app.leafdam.data.EditResult
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.schedule.historyDay

const val MESSAGE_ALREADY_CLOSED = "이 일정은 이미 기록했어요. 목록을 다시 불러왔어요."
const val MESSAGE_NOT_DUE_YET = "아직 물 줄 날이 아니에요. 목록을 다시 불러왔어요."
const val MESSAGE_NO_SCHEDULE = "물주기 일정이 없어 기록하지 않았어요."
const val MESSAGE_SAVE_FAILED = "저장하지 못했어요. 다시 시도해 주세요."
const val MESSAGE_UNDONE = "되돌렸어요. 전체 기록에는 ‘취소됨’으로 남아요."
const val MESSAGE_EDIT_REFUSED =
    "이 기록은 바꾸거나 취소할 수 없어요. 아직 취소하지 않은 가장 최근 기록만 바꿀 수 있어요. " +
        "그 뒤에 일정을 바꿨다면 이 기록을 바꾸거나 취소할 수 없어요."
const val LEGACY_DATE_NOTE = "날짜 미확정(이전 버전 기록)"

/** Button and history name of each kind. */
fun kindLabel(kind: WateringEventKind): String = when (kind) {
    WateringEventKind.COMPLETED -> "완료"
    WateringEventKind.SNOOZED -> "미루기"
    WateringEventKind.SKIPPED -> "건너뛰기"
}

private fun closedText(plantName: String, kind: WateringEventKind): String = when (kind) {
    WateringEventKind.COMPLETED -> "${plantName}에 물을 줬어요."
    WateringEventKind.SNOOZED -> "${plantName}의 물주기를 미뤘어요."
    WateringEventKind.SKIPPED -> "${plantName}의 물주기를 건너뛰었어요."
}

fun nextWateringText(dueEpochDay: Long, today: Today): String = "다음 물주기는 ${dateText(dueEpochDay, today.epochDay)}이에요."

/** Shown after watering, postponing or skipping [plantName] on 오늘. */
fun closeMessage(plantName: String, result: CloseResult, today: Today): String = when (result) {
    is CloseResult.Closed -> "${closedText(plantName, result.event.kind)} ${nextWateringText(result.nextDueEpochDay, today)}"
    CloseResult.AlreadyClosed -> MESSAGE_ALREADY_CLOSED
    CloseResult.NotDueYet -> MESSAGE_NOT_DUE_YET
    CloseResult.NoSchedule -> MESSAGE_NO_SCHEDULE
}

/**
 * One history row: date, kind and state. The date is the WD-2 recorded date; a legacy row says
 * its date is not fixed (docs/watering-event-recorded-date.md).
 */
fun historyLine(event: WateringEvent, today: Today): String = buildString {
    val day = event.historyDay(today.zone)
    append(dateText(day.epochDay, today.epochDay))
    if (!day.isFixed) append(" ").append(LEGACY_DATE_NOTE)
    append(" · ").append(kindLabel(event.kind))
    if (event.correctedAtEpochMillis != null) append(" · 정정됨")
    if (event.isCanceled) append(" · 취소됨")
}

/** When the next [label] is, in one line: "오늘 물주기", "다음 물주기 1월 14일 · 2일 뒤", "물주기 1월 12일 예정 · 2일 지남". */
fun nextDueText(label: String, dueEpochDay: Long, todayEpochDay: Long): String {
    val relative = dueLabel(dueEpochDay, todayEpochDay)
    val day = dateText(dueEpochDay, todayEpochDay)
    return when {
        dueEpochDay == todayEpochDay -> "오늘 $label"
        dueEpochDay > todayEpochDay -> "다음 $label $day · $relative"
        else -> "$label $day 예정 · $relative"
    }
}

/** What the user picks on the correction screen. */
sealed interface EventEdit {
    data class ChangeKind(val kind: WateringEventKind) : EventEdit
    data object Cancel : EventEdit
}

/** Asked before [edit] is applied to a record of [kind]. */
fun editQuestion(kind: WateringEventKind, edit: EventEdit): String = when (edit) {
    is EventEdit.ChangeKind -> "물주기 기록을 ${kindLabel(edit.kind)}로 바꿀까요?"
    EventEdit.Cancel -> "물주기 ${kindLabel(kind)}${objectParticle(kindLabel(kind))} 취소할까요?"
}

/**
 * What stays and what moves when [edit] is applied. [currentDue] is the schedule's due date now and
 * [newDue] the one it will get.
 */
fun editEffect(edit: EventEdit, currentDue: Long, newDue: Long, today: Today): String {
    val (kept, moves) = when (edit) {
        is EventEdit.ChangeKind -> "기록 날짜는 그대로예요." to "바뀌어요."
        EventEdit.Cancel -> "기록은 취소됨으로 남아요." to "돌아가요."
    }
    val newDay = dayLabel(newDue, today.epochDay)
    if (currentDue == newDue) return "$kept 다음 물주기는 ${newDay}로 같아요."
    return "$kept 다음 물주기가 ${dayLabel(currentDue, today.epochDay)}에서 ${newDay}로 $moves"
}

/** Shown after confirming an edit that did not apply. */
fun editMessage(result: EditResult): String? = when (result) {
    is EditResult.Done, EditResult.Unchanged -> null
    is EditResult.Refused -> MESSAGE_EDIT_REFUSED
}
