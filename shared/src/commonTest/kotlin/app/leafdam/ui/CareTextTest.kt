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

    private fun shown(values: RecordValues) = recordFields(values, today).map { it.value }

    @Test
    fun labelsAndHistoryLines() {
        assertEquals(listOf("비료", "분갈이"), CareType.entries.map(::careLabel))
        assertEquals(listOf("1월 12일 (화)", "비료 줌", "그대로"), shown(RecordValues.CareCompletionValues(done)))
        val canceled = done.copy(type = CareType.REPOTTING, canceledAtEpochMillis = 1)
        assertEquals(listOf("1월 12일 (화)", "분갈이함", "취소됨"), shown(RecordValues.CareCompletionValues(canceled)))
    }

    @Test
    fun whatTheAppSaysAfterTappingDone() {
        assertEquals(
            "산세베리아 분갈이 완료 · 다음 2월 10일",
            careCloseMessage("산세베리아", CareType.REPOTTING, CareCloseResult.Closed(done, jan12 + 29), today),
        )
        assertEquals(
            "아직 비료 줄 날이 아니에요. 목록을 다시 불러왔어요.",
            careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.NotDueYet, today),
        )
        assertEquals(
            "몬스테라 비료 완료 · 다음 2월 10일",
            careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.Closed(done, jan12 + 29), today),
        )
        assertEquals(
            "거실 창가에 둔 아주 큰… 비료 완료 · 다음 2028년 1월 12일",
            careCloseMessage("거실 창가에 둔 아주 큰 떡갈고무나무", CareType.FERTILIZING, CareCloseResult.Closed(done, jan12 + 365), today),
            "a long name leaves room for the date",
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
            "1월 12일에 남긴 비료 완료 기록은 취소됨으로 남아요. 다음 비료가 2월 10일 (수)에서 1월 11일 (월)로 돌아가요.",
            careCancelQuestion(done, jan12 + 29, today),
        )
        val day = CareSameDay(CareType.FERTILIZING, jan12, listOf(done.copy(id = "c-0", occurredAtEpochMillis = 1799708400000), done))
        assertEquals("1월 12일에 비료 완료가 2건 기록됐어요.", careSameDayNotice(day, today))
        assertEquals(
            "1월 12일 오전 8시 10분에 남긴 비료 완료 1건을 지워요. 같은 날 다른 완료 기록은 남고 다음 비료 날짜는 그대로예요. 다른 기기에서도 지워져요.",
            careSameDayDeleteQuestion(day, today, onlyHere = false),
        )
        assertEquals(
            "1월 12일에 분갈이 완료가 3건 기록됐어요.",
            careSameDayNotice(CareSameDay(CareType.REPOTTING, jan12, listOf(done, done, done)), today),
        )
    }

    @Test
    fun conflictScreenShowsCareRecordsWhole() {
        val schedule = RecordValues.CareScheduleValues(CareType.REPOTTING, 365, jan12)
        assertEquals("분갈이 일정", conflictRecordLabel(schedule))
        assertEquals(listOf(RecordField("주기", "1년마다"), RecordField("다음 분갈이", "1월 12일 (화)")), recordFields(schedule, today))
        val fertilizing = RecordValues.CareScheduleValues(CareType.FERTILIZING, 365, jan12)
        assertEquals(RecordField("주기", "365일마다"), recordFields(fertilizing, today).first(), "only repotting is counted in years")
        val record = RecordValues.CareCompletionValues(done)
        assertEquals("비료 기록", conflictRecordLabel(record))
        assertEquals(listOf("날짜", "기록", "상태"), recordFields(record, today).map { it.label })
    }

    @Test
    fun plantDeletionNamesEveryKindOfRecord() {
        assertEquals("식물과 일정, 돌봄 기록, 성장 기록과 사진이 모든 기기에서 지워져요. 되돌릴 수 없어요.", PLANT_DELETE_LOSS)
        assertEquals("이 기기에서 식물과 일정, 돌봄·성장 기록, 사진이 지워져요. 되돌릴 수 없어요.", PLANT_DELETE_LOSS_HERE)
        assertEquals("“몬스테라” 삭제할까요?", plantDeleteQuestion("몬스테라"))
        assertEquals("“Monstera” 삭제할까요?", plantDeleteQuestion("Monstera"))
    }

    @Test
    fun eachScheduleHasItsOwnIntervalsAndLimit() {
        assertEquals(IntervalChoices("물주기", listOf(7, 14, 30), 365), WATERING_INTERVALS)
        assertEquals(IntervalChoices("비료", listOf(14, 30, 60), 365), careIntervals(CareType.FERTILIZING))
        assertEquals(IntervalChoices("분갈이", listOf(180, 365, 730), 1095, inYears = true), careIntervals(CareType.REPOTTING))
        val repot = CareType.REPOTTING.maxIntervalDays
        assertEquals(ScheduleInput(1095, jan12 + 1095), checkSchedule(1095, jan12 + 1095, null, jan12, repot).input)
        assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, ERROR_NEXT_DAY_RANGE), checkSchedule(1096, jan12 + 1096, null, jan12, repot))
        val fertilizing = CareType.FERTILIZING.maxIntervalDays
        assertEquals(ERROR_INTERVAL, checkSchedule(366, jan12, null, jan12, fertilizing).intervalError)
        // The saved day stays when only the interval changes.
        assertEquals(ScheduleInput(30, jan12 - 3), checkSchedule(30, jan12 - 3, jan12 - 3, jan12, fertilizing).input)
    }
}
