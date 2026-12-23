package app.leafdam.ui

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
    private val seoul = TimeZone.of("Asia/Seoul")
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()

    /** Recorded 2027-01-12 08:10 KST. */
    private val done = CareCompletion(
        "c-1", 1, CareType.FERTILIZING, 1799708700000 + 5 * 60_000, RecordedDate.Fixed(jan12, "Asia/Seoul"), jan12 - 1, jan12 + 29,
    )

    @Test
    fun labelsAndHistoryLines() {
        assertEquals(listOf("비료", "분갈이"), CareType.entries.map(::careLabel))
        assertEquals("2027-01-12 · 비료 완료", careHistoryLine(done))
        assertEquals("2027-01-12 · 분갈이 완료 · 취소됨", careHistoryLine(done.copy(type = CareType.REPOTTING, canceledAtEpochMillis = 1)))
    }

    @Test
    fun whatTheHomeScreenSaysAfterTappingDone() {
        assertEquals(
            "몬스테라 비료를 완료했어요. 다음 비료: 2027-02-10. 상세에서 취소할 수 있어요.",
            careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.Closed(done, jan12 + 29)),
        )
        assertEquals(MESSAGE_ALREADY_CLOSED, careCloseMessage("몬스테라", CareType.REPOTTING, CareCloseResult.AlreadyClosed))
        assertEquals("아직 분갈이 일정이 오지 않았어요. 목록을 새로 불러왔어요.", careCloseMessage("몬스테라", CareType.REPOTTING, CareCloseResult.NotDueYet))
        assertEquals("비료 일정이 없어 기록하지 않았어요.", careCloseMessage("몬스테라", CareType.FERTILIZING, CareCloseResult.NoSchedule))
    }

    @Test
    fun questionsNameTheDatesThatChange() {
        assertEquals(
            "2027-01-12 비료 완료 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 2027-01-11 회차가 다시 열려요. " +
                "다음 비료: 2027-02-10 → 2027-01-11",
            careCancelQuestion(done, jan12 + 29),
        )
        val day = CareSameDay(CareType.FERTILIZING, jan12, listOf(done.copy(id = "c-0", occurredAtEpochMillis = 1799708400000), done))
        assertEquals("같은 날 두 번 기록됨 · 2027-01-12 비료 완료 2건", careSameDayNotice(day))
        assertEquals(
            "2027-01-12 08:10에 기록한 비료 완료 1건을 지울까요? 같은 날 다른 완료 기록은 남고 다음 비료 일정은 그대로예요. 다른 기기에서도 지워져요.",
            careSameDayDeleteQuestion(day, seoul),
        )
        assertEquals(
            "같은 날 3번 기록됨 · 2027-01-12 분갈이 완료 3건",
            careSameDayNotice(CareSameDay(CareType.REPOTTING, jan12, listOf(done, done, done))),
        )
    }

    @Test
    fun conflictScreenShowsCareRecordsWhole() {
        val schedule = RecordValues.CareScheduleValues(CareType.REPOTTING, 365, jan12)
        assertEquals("분갈이 일정", conflictRecordLabel(schedule))
        assertEquals("365일마다 · 다음 분갈이 2027-01-12", conflictValueText(schedule, seoul))
        val record = RecordValues.CareCompletionValues(done)
        assertEquals("비료 기록", conflictRecordLabel(record))
        assertEquals("2027-01-12 · 비료 완료", conflictValueText(record, seoul))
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
    fun scheduleFormErrorsNameTheScheduleAndItsLimit() {
        // Watering is the default label.
        assertEquals("물주기 주기를 1~365일 사이로 입력해 주세요.", ERROR_INTERVAL)
        assertEquals("다음 물주기는 0~365 사이의 숫자(일 후)로 입력해 주세요. 0은 오늘입니다.", ERROR_NEXT_IN)
        val repot = CareType.REPOTTING.maxIntervalDays
        assertEquals(ScheduleInput(1095, 1095), parseScheduleInput("1095", "1095", hasSchedule = false, maxDays = repot, label = "분갈이").input)
        assertEquals(
            ScheduleInputResult(
                null,
                "분갈이 주기를 1~1095일 사이로 입력해 주세요.",
                "다음 분갈이는 0~1095 사이의 숫자(일 후)로 입력해 주세요. 0은 오늘입니다.",
            ),
            parseScheduleInput("1096", "1096", hasSchedule = false, maxDays = repot, label = "분갈이"),
        )
        assertEquals(
            "비료 주기를 1~365일 사이로 입력해 주세요.",
            parseScheduleInput("366", "0", hasSchedule = false, maxDays = CareType.FERTILIZING.maxIntervalDays, label = "비료").intervalError,
        )
        assertEquals(ScheduleInput(30, null), parseScheduleInput("30", "", hasSchedule = true, maxDays = 365, label = "비료").input)
    }
}
