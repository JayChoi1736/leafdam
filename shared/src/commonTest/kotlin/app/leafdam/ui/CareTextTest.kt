package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareType
import app.leafdam.data.RecordValues
import app.leafdam.data.RecordedDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

class CareTextTest {
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()
    private val today = Today(jan12, TimeZone.of("Asia/Seoul"))

    /** Recorded 2027-01-12 08:10 KST. */
    private val done = CareCompletion(
        "c-1", 1, CareType.FERTILIZING, 1799708700000 + 5 * 60_000, RecordedDate.Fixed(jan12, "Asia/Seoul"), jan12 - 1, jan12 + 29,
    )

    @Test
    fun labelsAndHistoryLines() {
        assertEquals(listOf("비료", "분갈이"), CareType.entries.map(::careLabel))
        assertEquals("1월 12일 · 비료 완료", careHistoryLine(done, today))
        assertEquals("1월 12일 · 분갈이 완료 · 취소됨", careHistoryLine(done.copy(type = CareType.REPOTTING, canceledAtEpochMillis = 1), today))
    }

    @Test
    fun whatTheAppSaysAfterTappingDone() {
        assertEquals(
            "산세베리아를 분갈이했어요. 다음 분갈이 예정일은 2월 10일이에요.",
            careCloseMessage("산세베리아", CareType.REPOTTING, CareCloseResult.Closed(done, jan12 + 29), today),
        )
        assertEquals(
            "아직 비료 줄 날이 아니에요. 목록을 다시 불러왔어요.",
            careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.NotDueYet, today),
        )
        assertEquals(
            "몬스테라에 비료를 줬어요. 다음 비료 예정일은 2월 10일이에요.",
            careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.Closed(done, jan12 + 29), today),
        )
        assertEquals(MESSAGE_ALREADY_CLOSED, careCloseMessage("몬스테라", CareType.REPOTTING, CareCloseResult.AlreadyClosed, today))
        assertEquals(
            "아직 분갈이할 날이 아니에요. 목록을 다시 불러왔어요.",
            careCloseMessage("몬스테라", CareType.REPOTTING, CareCloseResult.NotDueYet, today),
        )
        assertEquals("비료 일정이 없어 기록하지 않았어요.", careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.NoSchedule, today))
    }

    @Test
    fun questionsNameTheDatesThatChange() {
        assertEquals(
            "1월 12일 비료 완료 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 1월 11일 회차가 다시 열려요. 다음 비료 2월 10일 → 1월 11일",
            careCancelQuestion(done, jan12 + 29, today),
        )
        val day = CareSameDay(CareType.FERTILIZING, jan12, listOf(done.copy(id = "c-0", occurredAtEpochMillis = 1799708400000), done))
        assertEquals("같은 날 두 번 기록됨 · 1월 12일 비료 완료 2건", careSameDayNotice(day, today))
        assertEquals(
            "1월 12일 08:10에 기록한 비료 완료 1건을 지울까요? 같은 날 다른 완료 기록은 남고 다음 비료 일정은 그대로예요. 다른 기기에서도 지워져요.",
            careSameDayDeleteQuestion(day, today),
        )
        assertEquals(
            "같은 날 3번 기록됨 · 1월 12일 분갈이 완료 3건",
            careSameDayNotice(CareSameDay(CareType.REPOTTING, jan12, listOf(done, done, done)), today),
        )
    }

    @Test
    fun conflictScreenShowsCareRecordsWhole() {
        val schedule = RecordValues.CareScheduleValues(CareType.REPOTTING, 365, jan12)
        assertEquals("분갈이 일정", conflictRecordLabel(schedule))
        assertEquals("365일마다 · 다음 분갈이 1월 12일", conflictValueText(schedule, today))
        val record = RecordValues.CareCompletionValues(done)
        assertEquals("비료 기록", conflictRecordLabel(record))
        assertEquals("1월 12일 · 비료 완료", conflictValueText(record, today))
    }

    @Test
    fun plantDeletionNamesEveryKindOfRecord() {
        assertEquals(
            "몬스테라와 관리 일정·이력, 성장 기록을 모든 기기에서 지워요. 되돌릴 수 없어요.",
            plantDeleteQuestion("몬스테라"),
        )
        assertEquals("선인장과 관리 일정·이력, 성장 기록을 모든 기기에서 지워요. 되돌릴 수 없어요.", plantDeleteQuestion("선인장"))
        assertEquals("Monstera와(과) 관리 일정·이력, 성장 기록을 모든 기기에서 지워요. 되돌릴 수 없어요.", plantDeleteQuestion("Monstera"))
    }

    @Test
    fun eachScheduleHasItsOwnIntervalsAndLimit() {
        assertEquals(IntervalChoices("물주기", listOf(7, 14, 30), 365), WATERING_INTERVALS)
        assertEquals(IntervalChoices("비료", listOf(14, 30, 60), 365), careIntervals(CareType.FERTILIZING))
        assertEquals(IntervalChoices("분갈이", listOf(180, 365, 730), 1095), careIntervals(CareType.REPOTTING))
        val repot = CareType.REPOTTING.maxIntervalDays
        assertEquals(ScheduleInput(1095, jan12 + 1095), checkSchedule(1095, jan12 + 1095, null, jan12, repot).input)
        assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, ERROR_NEXT_DAY_RANGE), checkSchedule(1096, jan12 + 1096, null, jan12, repot))
        val fertilizing = CareType.FERTILIZING.maxIntervalDays
        assertEquals(ERROR_INTERVAL, checkSchedule(366, jan12, null, jan12, fertilizing).intervalError)
        // The saved day stays when only the interval changes.
        assertEquals(ScheduleInput(30, jan12 - 3), checkSchedule(30, jan12 - 3, jan12 - 3, jan12, fertilizing).input)
    }
}
