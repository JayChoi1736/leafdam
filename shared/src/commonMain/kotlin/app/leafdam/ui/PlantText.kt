package app.leafdam.ui

private const val SHORT_NAME = 14

/** [name] where the rest of a line matters more than its end. */
fun shortName(name: String): String = if (name.length <= SHORT_NAME) name else name.take(SHORT_NAME - 1).trimEnd() + "…"

/** [name] as the object of a sentence, without a particle that would have to fit how it is read. */
fun quoted(name: String): String = "“$name”"

/** A schedule of one [kind] of care, whichever table it comes from. */
data class PlannedCare(val kind: RecordKind, val intervalDays: Int, val nextDueEpochDay: Long)

/** The care that comes first; on one day watering goes before fertilizing and that before repotting. */
fun nextCare(planned: List<PlannedCare>): PlannedCare? = planned.minWithOrNull(compareBy({ it.nextDueEpochDay }, { it.kind }))

/** The one sentence the plant's screen is about: "오늘 물 줄 날이에요", "3일 뒤에 물 주면 돼요", "물 줄 날이 2일 지났어요". */
fun nextCareHeadline(care: PlannedCare, todayEpochDay: Long): String {
    val (dayOf, doing) = when (care.kind) {
        RecordKind.WATERING -> "물 줄 날" to "물 주면"
        RecordKind.FERTILIZING -> "비료 줄 날" to "비료 주면"
        RecordKind.REPOTTING -> "분갈이할 날" to "분갈이하면"
        RecordKind.GROWTH -> error("Growth records have no schedule")
    }
    return when (val days = care.nextDueEpochDay - todayEpochDay) {
        0L -> "오늘 ${dayOf}이에요"
        1L -> "내일 $doing 돼요"
        else -> if (days > 0) "${days}일 뒤에 $doing 돼요" else "${dayOf}이 ${-days}일 지났어요"
    }
}

/** The next watering on a plant's card, drawn short: "물주기 3일 뒤". */
fun wateringBadge(dueEpochDay: Long?, todayEpochDay: Long): String =
    if (dueEpochDay == null) "물주기 일정 없음" else "물주기 ${dueLabel(dueEpochDay, todayEpochDay)}"
