package app.leafdam.ui

import app.leafdam.data.CareCompletion
import app.leafdam.data.CareType
import app.leafdam.data.GrowthRecord
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.schedule.historyDay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.YearMonth
import kotlinx.datetime.number
import kotlinx.datetime.yearMonth

/** What a plant's history is made of. All but [GROWTH] also have a schedule; [careType] is null for watering's own tables. */
enum class RecordKind(val label: String, val careType: CareType? = null) {
    WATERING("물주기"),
    FERTILIZING("비료", CareType.FERTILIZING),
    REPOTTING("분갈이", CareType.REPOTTING),
    GROWTH("성장"),
}

val CareType.recordKind: RecordKind get() = RecordKind.entries.first { it.careType == this }

/** One record in a plant's history: on [epochDay], made at [atMillis]. */
sealed interface HistoryEntry {
    val kind: RecordKind
    val epochDay: Long
    val atMillis: Long

    /** [index]: its place among the waterings, newest first. [dayIsFixed] is false for a record that kept only the instant (WD-2). */
    data class Watering(val event: WateringEvent, val index: Int, override val epochDay: Long, val dayIsFixed: Boolean) : HistoryEntry {
        override val kind get() = RecordKind.WATERING
        override val atMillis get() = event.occurredAtEpochMillis
    }

    /** [index]: its place among the fertilizing and repotting completions, newest first. */
    data class Care(val completion: CareCompletion, val index: Int) : HistoryEntry {
        override val kind get() = completion.type.recordKind
        override val epochDay get() = completion.recordedDate.epochDay
        override val atMillis get() = completion.occurredAtEpochMillis
    }

    /** [index]: its place among the growth records, newest first. */
    data class Growth(val record: GrowthRecord, val index: Int) : HistoryEntry {
        override val kind get() = RecordKind.GROWTH
        override val epochDay get() = record.epochDay
        override val atMillis get() = record.createdAtEpochMillis
    }
}

/** Everything recorded about a plant, the latest day first and on one day the latest record first. Each list comes newest first. */
fun historyOf(waterings: List<WateringEvent>, care: List<CareCompletion>, growth: List<GrowthRecord>, zone: TimeZone): List<HistoryEntry> {
    val entries = waterings.mapIndexed { index, event -> event.historyDay(zone).let { HistoryEntry.Watering(event, index, it.epochDay, it.isFixed) } } +
        care.mapIndexed { index, completion -> HistoryEntry.Care(completion, index) } +
        growth.mapIndexed { index, record -> HistoryEntry.Growth(record, index) }
    return entries.sortedWith(compareByDescending<HistoryEntry> { it.epochDay }.thenByDescending { it.atMillis })
}

fun monthOf(epochDay: Long): YearMonth = LocalDate.fromEpochDays(epochDay).yearMonth

/** "1월"; with the year when it is not this one: "2026년 12월". */
fun monthLabel(month: YearMonth, todayEpochDay: Long): String =
    if (month.year == monthOf(todayEpochDay).year) "${month.month.number}월" else "${month.year}년 ${month.month.number}월"

/** What was done, as the history calls it; the buttons that record it have their own words. */
fun wateringTitle(kind: WateringEventKind): String = when (kind) {
    WateringEventKind.COMPLETED -> "물 줌"
    WateringEventKind.SNOOZED -> "물주기 미룸"
    WateringEventKind.SKIPPED -> "물주기 건너뜀"
}

fun careTitle(type: CareType): String = when (type) {
    CareType.FERTILIZING -> "비료 줌"
    CareType.REPOTTING -> "분갈이함"
}

/** In place of [wateringTitle] or [careTitle] once the record was taken back: "물주기 취소". */
fun canceledTitle(kind: RecordKind): String = "${kind.label} 취소"

/** What the canceled record had said: "물 줌" as "‘물 줌’ 기록을 취소했어요". */
fun canceledNote(title: String): String = "‘$title’ 기록을 취소했어요"

const val MARK_CHANGED = "바뀜"
const val MARK_CANCELED = "취소됨"

const val NOTE_DAY_NOT_FIXED = "예전 기록이라 날짜가 달라 보일 수 있어요."
