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
    return "${dateText(completion.recordedDate.epochDay, today.epochDay)}에 남긴 $label 완료 기록은 취소됨으로 남아요. " +
        "다음 ${label}가 ${dayLabel(currentDue, today.epochDay)}에서 ${dayLabel(completion.closedDueEpochDay, today.epochDay)}로 돌아가요."
}

/** CF-4 for fertilizing and repotting: the notice for a day with more than one completion of one type. */
fun careSameDayNotice(day: CareSameDay, today: Today): String = repeatedText(day.epochDay, careLabel(day.type), day.completions.size, today)

/** CF-4: asked before "하나 지우기" deletes the day's latest completion of that type. */
fun careSameDayDeleteQuestion(day: CareSameDay, today: Today): String =
    deleteRepeatText(day.epochDay, day.repeat.occurredAtEpochMillis, careLabel(day.type), today)
