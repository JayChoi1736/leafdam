package app.leafdam.ui

import app.leafdam.data.RecordValues
import app.leafdam.data.RecordedDate
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncState
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

class SyncTextTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val day = LocalDate.parse("2027-01-12").toEpochDays()

    private fun completion(id: String, at: String) =
        WateringEvent(id, 1, WateringEventKind.COMPLETED, Instant.parse(at).toEpochMilliseconds(), RecordedDate.Fixed(day, "Asia/Seoul"))

    @Test
    fun everyStateSaysTheRecordIsKeptOnThisDevice() {
        assertEquals("동기화 대기 · 이 기기에 저장됨", syncLabel(SyncState.WAITING))
        assertEquals("동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요", syncLabel(SyncState.FAILED))
        assertEquals("다른 기기에서 바뀐 기록은 보내지 않았어요.", syncLabel(SyncState.CONFLICT))
        SyncState.entries.forEach {
            val opening = if (it == SyncState.CONFLICT) "다른 기기에서 바뀐 기록은" else "동기화 "
            assertTrue(syncLabel(it).startsWith(opening), it.name)
        }
    }

    @Test
    fun eachSideOfAConflictShowsTheWholeRecord() {
        assertEquals("동기화 충돌 해결 (2건)", conflictButtonLabel(2))
        val plant = RecordValues.PlantValues("몬스테라", null)
        assertEquals("식물 이름·장소", conflictRecordLabel(plant))
        assertEquals("몬스테라, 장소 입력 안 함", conflictValueText(plant, seoul))
        assertEquals("몬스테라 큰 화분, 거실", conflictValueText(RecordValues.PlantValues("몬스테라 큰 화분", "거실"), seoul))
        val schedule = RecordValues.ScheduleValues(7, LocalDate.parse("2027-01-19").toEpochDays())
        assertEquals("물주기 일정", conflictRecordLabel(schedule))
        assertEquals("7일마다 · 다음 물주기 2027-01-19", conflictValueText(schedule, seoul))
        val canceled = RecordValues.EventValues(completion("e", "2027-01-12T01:00:00Z").copy(canceledAtEpochMillis = 1))
        assertEquals("물주기 기록", conflictRecordLabel(canceled))
        assertEquals("2027-01-12 · 완료 · 취소됨", conflictValueText(canceled, seoul))
        val note = RecordValues.GrowthValues(day, "물 500ml")
        assertEquals("성장 기록", conflictRecordLabel(note))
        assertEquals("2027-01-12 · 물 500ml", conflictValueText(note, seoul))
        assertEquals("2027-01-12 · 메모 없음", conflictValueText(note.copy(memo = ""), seoul))
    }

    @Test
    fun aDayWithMoreThanOneCompletionSaysSoAndAsksBeforeDeletingTheLaterOne() {
        val two = SameDayCompletions(day, listOf(completion("a", "2027-01-11T23:00:00Z"), completion("b", "2027-01-11T23:05:00Z")))
        assertEquals("같은 날 두 번 기록됨 · 2027-01-12 완료 2건", sameDayNotice(two))
        assertEquals(
            "2027-01-12 08:05에 기록한 완료 1건을 지울까요? 같은 날 다른 완료 기록은 남고 다음 물주기는 그대로예요. 다른 기기에서도 지워져요.",
            sameDayDeleteQuestion(two, seoul),
        )
        val three = two.copy(events = two.events + completion("c", "2027-01-12T03:00:00Z"))
        assertEquals("같은 날 3번 기록됨 · 2027-01-12 완료 3건", sameDayNotice(three))
        assertTrue(sameDayDeleteQuestion(three, seoul).startsWith("2027-01-12 12:00에 기록한"), "the latest one, in the zone shown")
    }
}
