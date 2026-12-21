package app.leafdam.ui

import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareType
import kotlinx.datetime.TimeZone

/** What the screens call [type]. */
fun careLabel(type: CareType): String = when (type) {
    CareType.FERTILIZING -> "비료"
    CareType.REPOTTING -> "분갈이"
}

/** One care history row: the WD-2 recorded date, what was done, and whether it was taken back. */
fun careHistoryLine(completion: CareCompletion): String = buildString {
    append(formatEpochDay(completion.recordedDate.epochDay))
    append(" · ").append(careLabel(completion.type)).append(" 완료")
    if (completion.isCanceled) append(" · 취소됨")
}

/** Shown on the home screen after tapping 완료 on [plantName]'s [type]. */
fun careCloseMessage(plantName: String, type: CareType, result: CareCloseResult): String = when (result) {
    is CareCloseResult.Closed ->
        "$plantName: ${careLabel(type)} 완료로 기록했어요. 다음 ${careLabel(type)} ${formatEpochDay(result.nextDueEpochDay)}. " +
            "잘못 눌렀다면 식물 상세에서 취소할 수 있어요."
    CareCloseResult.AlreadyClosed -> MESSAGE_ALREADY_CLOSED
    CareCloseResult.NotDueYet -> "아직 ${careLabel(type)} 일정이 오지 않았어요. 목록을 새로 불러왔어요."
    CareCloseResult.NoSchedule -> "${careLabel(type)} 일정이 없어 기록하지 않았어요."
}

/** Asked before the latest completion is taken back; [currentDue] is the schedule's due date now. */
fun careCancelQuestion(completion: CareCompletion, currentDue: Long): String {
    val label = careLabel(completion.type)
    return "${formatEpochDay(completion.recordedDate.epochDay)} $label 완료 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 " +
        "${formatEpochDay(completion.closedDueEpochDay)} 회차가 다시 열려요. " +
        "다음 $label: ${formatEpochDay(currentDue)} → ${formatEpochDay(completion.closedDueEpochDay)}"
}

/** CF-4 for fertilizing and repotting: the notice for a day with more than one completion of one type. */
fun careSameDayNotice(day: CareSameDay): String {
    val count = day.completions.size
    val times = if (count == 2) "두 번" else "${count}번"
    return "같은 날 $times 기록됨 · ${formatEpochDay(day.epochDay)} ${careLabel(day.type)} 완료 ${count}건"
}

/** CF-4: asked before "하나 지우기" deletes the day's latest completion of that type. */
fun careSameDayDeleteQuestion(day: CareSameDay, currentZone: TimeZone): String {
    val label = careLabel(day.type)
    return "${formatEpochDay(day.epochDay)} ${timeOf(day.repeat.occurredAtEpochMillis, currentZone)}에 기록한 $label 완료 1건을 지울까요? " +
        "같은 날 다른 완료 기록은 남고 다음 $label 일정은 그대로예요. 다른 기기에서도 지워져요."
}
