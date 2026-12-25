package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareType

/** What the screens call [type]. */
fun careLabel(type: CareType): String = when (type) {
    CareType.FERTILIZING -> "비료"
    CareType.REPOTTING -> "분갈이"
}

/** One care history row: the WD-2 recorded date, what was done, and whether it was taken back. */
fun careHistoryLine(completion: CareCompletion, today: Today): String = buildString {
    append(dateText(completion.recordedDate.epochDay, today.epochDay))
    append(" · ").append(careLabel(completion.type)).append(" 완료")
    if (completion.isCanceled) append(" · 취소됨")
}

/** Shown after the user marked [plantName]'s [type] done on 오늘. */
fun careCloseMessage(plantName: String, type: CareType, result: CareCloseResult, today: Today): String = when (result) {
    is CareCloseResult.Closed ->
        "${careDoneText(plantName, type)} 다음 ${careLabel(type)} 예정일은 ${dateText(result.nextDueEpochDay, today.epochDay)}이에요."
    CareCloseResult.AlreadyClosed -> MESSAGE_ALREADY_CLOSED
    CareCloseResult.NotDueYet ->
        "아직 ${if (type == CareType.FERTILIZING) "비료 줄" else "분갈이할"} 날이 아니에요. 목록을 다시 불러왔어요."
    CareCloseResult.NoSchedule -> "${careLabel(type)} 일정이 없어 기록하지 않았어요."
}

private fun careDoneText(plantName: String, type: CareType): String = when (type) {
    CareType.FERTILIZING -> "${plantName}에 비료를 줬어요."
    CareType.REPOTTING -> "$plantName${objectParticle(plantName)} 분갈이했어요."
}

/** Asked before the latest completion is taken back; [currentDue] is the schedule's due date now. */
fun careCancelQuestion(completion: CareCompletion, currentDue: Long, today: Today): String {
    val label = careLabel(completion.type)
    return "${dateText(completion.recordedDate.epochDay, today.epochDay)} $label 완료 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 " +
        "${dateText(completion.closedDueEpochDay, today.epochDay)} 회차가 다시 열려요. " +
        "다음 $label ${dateText(currentDue, today.epochDay)} → ${dateText(completion.closedDueEpochDay, today.epochDay)}"
}

/** CF-4 for fertilizing and repotting: the notice for a day with more than one completion of one type. */
fun careSameDayNotice(day: CareSameDay, today: Today): String {
    val count = day.completions.size
    val times = if (count == 2) "두 번" else "${count}번"
    return "같은 날 $times 기록됨 · ${dateText(day.epochDay, today.epochDay)} ${careLabel(day.type)} 완료 ${count}건"
}

/** CF-4: asked before "하나 지우기" deletes the day's latest completion of that type. */
fun careSameDayDeleteQuestion(day: CareSameDay, today: Today): String {
    val label = careLabel(day.type)
    return "${dateText(day.epochDay, today.epochDay)} ${timeOf(day.repeat.occurredAtEpochMillis, today.zone)}에 기록한 $label 완료 1건을 지울까요? " +
        "같은 날 다른 완료 기록은 남고 다음 $label 일정은 그대로예요. 다른 기기에서도 지워져요."
}
