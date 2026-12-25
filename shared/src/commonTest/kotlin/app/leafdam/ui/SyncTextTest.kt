package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.ConflictChoice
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
    private val day = LocalDate.parse("2027-01-12").toEpochDays()
    private val today = Today(day, TimeZone.of("Asia/Seoul"))

    private fun completion(id: String, at: String) =
        WateringEvent(id, 1, WateringEventKind.COMPLETED, Instant.parse(at).toEpochMilliseconds(), RecordedDate.Fixed(day, "Asia/Seoul"))

    private fun shown(values: RecordValues) = recordFields(values, today).map { it.label to it.value }

    @Test
    fun everyStateSaysTheRecordIsKeptOnThisDevice() {
        assertEquals("이 기기에 저장했어요. 아직 보내지 않았어요.", syncLabel(SyncState.WAITING))
        assertEquals("보내지 못했어요. 이 기기에 저장했으며 자동으로 다시 보내요.", syncLabel(SyncState.FAILED))
        assertEquals("다른 기기에서 바뀐 기록이라 보내지 않았어요. 남길 내용을 골라 주세요.", syncLabel(SyncState.CONFLICT))
        SyncState.entries.forEach {
            val kept = if (it == SyncState.CONFLICT) "보내지 않았어요" else "이 기기에"
            assertTrue(kept in syncLabel(it), it.name)
        }
        assertEquals(SyncState.entries.size, SyncState.entries.map(::syncBadge).distinct().size, "the list tells the states apart")
    }

    @Test
    fun todayNamesThePlantWhoseRecordsWaitOrCountsThePlants() {
        assertEquals("확인이 필요한 기록 2건", conflictNoticeTitle(2))
        assertEquals("몬스테라의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 골라 주세요.", conflictNoticeText(listOf("몬스테라")))
        assertEquals(
            "식물 2개의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 하나씩 골라 주세요.",
            conflictNoticeText(listOf("몬스테라", "스투키")),
        )
    }

    @Test
    fun eachSideOfAConflictShowsTheWholeRecord() {
        assertEquals("기록 2건 비교하기", conflictButtonLabel(2))
        val plant = RecordValues.PlantValues("몬스테라", null)
        assertEquals("식물 정보", conflictRecordName(plant, today))
        assertEquals(listOf("이름" to "몬스테라", "장소" to null), shown(plant))
        assertEquals(listOf("이름" to "몬스테라 큰 화분", "장소" to "거실"), shown(RecordValues.PlantValues("몬스테라 큰 화분", "거실")))
        val schedule = RecordValues.ScheduleValues(7, LocalDate.parse("2027-01-19").toEpochDays())
        assertEquals("물주기 일정", conflictRecordName(schedule, today))
        assertEquals(listOf("주기" to "7일마다", "다음 물주기" to "1월 19일 (화)"), shown(schedule))
        val canceled = RecordValues.EventValues(completion("e", "2027-01-12T01:00:00Z").copy(canceledAtEpochMillis = 1))
        assertEquals("물주기 기록 · 1월 12일", conflictRecordName(canceled, today))
        assertEquals(listOf("날짜" to "1월 12일 (화)", "기록" to "물 줌", "상태" to "취소됨"), shown(canceled))
        val note = RecordValues.GrowthValues(day, "물 500ml")
        assertEquals("성장 기록 · 1월 12일", conflictRecordName(note, today))
        assertEquals(listOf("날짜" to "1월 12일 (화)", "메모" to "물 500ml"), shown(note))
        assertEquals("메모" to null, shown(note.copy(memo = "")).last())
        val long = "가".repeat(500)
        assertEquals(long, shown(note.copy(memo = long)).last().second, "never shortened")
    }

    @Test
    fun aConflictNamesWhatDiffersAndWhatEachPickDoes() {
        val mine = RecordValues.PlantValues("몬스테라", "거실")
        fun against(name: String, location: String?) = editConflictText(mine, RecordValues.PlantValues(name, location), today)
        assertEquals("장소가 두 기기에서 다르게 바뀌었어요.", against("몬스테라", "베란다"))
        assertEquals("이름이 두 기기에서 다르게 바뀌었어요.", against("몬이", "거실"))
        assertEquals("이름, 장소가 두 기기에서 다르게 바뀌었어요. 다른 기기에는 장소가 비어 있어요.", against("몬이", null))
        assertEquals("두 기기에서 똑같이 바꿨어요. 이대로 두면 확인이 끝나요.", against("몬스테라", "거실"))
        assertEquals("이 기기 내용 남기기" to "다른 기기도 이 내용으로 바뀌어요.", ConflictChoice.MINE.let { conflictChoiceLabel(it) to conflictChoiceEffect(it) })
        assertEquals("다른 기기 내용 남기기" to "이 기기에서 바꾼 내용은 사라져요.", ConflictChoice.THEIRS.let { conflictChoiceLabel(it) to conflictChoiceEffect(it) })
    }

    private fun assertEmptyDiffersFromEveryTypedValue(label: String, empty: RecordValues, typed: (String) -> RecordValues) {
        val lead = "${label}가 두 기기에서 다르게 바뀌었어요."
        for (words in listOf(EMPTY_VALUE, "정하지 않음", "메모 없음", "거실")) {
            assertEquals(label to null, shown(empty).last(), words)
            assertEquals(label to words, shown(typed(words)).last())
            assertEquals("$lead 이 기기에는 ${label}가 비어 있어요.", editConflictText(empty, typed(words), today))
            assertEquals("$lead 다른 기기에는 ${label}가 비어 있어요.", editConflictText(typed(words), empty, today))
            assertEquals(lead, editConflictText(typed(words), typed("$words 창가"), today))
        }
    }

    @Test
    fun anEmptyPlaceIsNeverShownAsWordsTheUserTyped() =
        assertEmptyDiffersFromEveryTypedValue("장소", RecordValues.PlantValues("몬스테라", null)) { RecordValues.PlantValues("몬스테라", it) }

    @Test
    fun anEmptyMemoIsNeverShownAsWordsTheUserTyped() =
        assertEmptyDiffersFromEveryTypedValue("메모", RecordValues.GrowthValues(day, "")) { RecordValues.GrowthValues(day, it) }

    @Test
    fun onlyEqualRecordsAreSaidToBeTheSame() {
        val same = "두 기기에서 똑같이 바꿨어요. 이대로 두면 확인이 끝나요."
        val empty = RecordValues.PlantValues("몬스테라", null)
        assertEquals(same, editConflictText(empty, empty.copy(), today))
        assertEquals("이름이 두 기기에서 다르게 바뀌었어요.", editConflictText(empty, empty.copy(name = "몬이"), today), "empty on both sides")
        val canceled = RecordValues.EventValues(completion("e", "2027-01-12T01:00:00Z").copy(canceledAtEpochMillis = 1))
        val later = RecordValues.EventValues(canceled.event.copy(canceledAtEpochMillis = 2))
        assertEquals(shown(canceled), shown(later))
        assertEquals("여기에 보이는 내용은 같지만, 고친 시각처럼 보이지 않는 정보가 서로 달라요.", editConflictText(canceled, later, today))
    }

    @Test
    fun aDayWithMoreThanOneCompletionSaysSoAndAsksBeforeDeletingTheLaterOne() {
        val two = SameDayCompletions(day, listOf(completion("a", "2027-01-11T23:00:00Z"), completion("b", "2027-01-11T23:05:00Z")))
        assertEquals("1월 12일에 물주기 완료가 2건 기록됐어요.", sameDayNotice(two, today))
        assertEquals(
            "1월 12일 오전 8시 5분에 남긴 물주기 완료 1건을 지워요. 같은 날 다른 완료 기록은 남고 다음 물주기 날짜는 그대로예요. 다른 기기에서도 지워져요.",
            sameDayDeleteQuestion(two, today, onlyHere = false),
        )
        assertEquals(
            "1월 12일 오전 8시 5분에 남긴 물주기 완료 1건을 지워요. 같은 날 다른 완료 기록은 남고 다음 물주기 날짜는 그대로예요.",
            sameDayDeleteQuestion(two, today, onlyHere = true),
            "without an account there is no other device",
        )
        val three = two.copy(events = two.events + completion("c", "2027-01-12T03:00:00Z"))
        assertEquals("1월 12일에 물주기 완료가 3건 기록됐어요.", sameDayNotice(three, today))
        assertTrue(sameDayDeleteQuestion(three, today, onlyHere = false).startsWith("1월 12일 오후 12시에 남긴"), "the latest one, in the zone shown")
        val midnight = two.copy(events = two.events + completion("d", "2027-01-12T15:30:00Z"))
        assertTrue("오전 12시 30분에" in sameDayDeleteQuestion(midnight, today, onlyHere = false))
    }
}
