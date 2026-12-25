package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.Season
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.SuggestionBasis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

class SuggestionTextTest {
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()
    private val today = Today(jan12, TimeZone.of("Asia/Seoul"))

    private fun suggestion(kind: ScheduleKind, basis: SuggestionBasis, from: Int, to: Int) =
        CycleSuggestion(kind, basis, from, jan12, to, jan12 + 2)

    @Test
    fun labels() {
        assertEquals(listOf("물주기", "비료", "분갈이"), ScheduleKind.entries.map(::scheduleKindLabel))
        assertEquals(listOf("말라 있음", "촉촉함", "축축함", "굳어서 물이 잘 안 빠짐"), SoilState.entries.map(::soilLabel))
        assertEquals(listOf("봄", "여름", "가을", "겨울"), Season.entries.map(::seasonLabel))
        assertEquals("흙 상태: 축축함 · 계절: 겨울", suggestionCondition(SoilState.WET, Season.WINTER))
        assertEquals("흙 상태: 굳어서 물이 잘 안 빠짐 · 계절: 봄", suggestionCondition(SoilState.COMPACTED, Season.SPRING))
    }

    @Test
    fun fixedSentences() {
        assertEquals(
            "흙 상태를 골라 주세요. 계절과 최근 관리 간격을 함께 살펴 주기를 제안해요. 승인하기 전에는 일정이 바뀌지 않아요.",
            SUGGESTION_INTRO,
        )
        assertEquals("바꿀 주기가 없어요.", SUGGESTIONS_NONE)
        assertEquals("식물 상세에서 물주기·비료·분갈이 일정을 먼저 설정해 주세요.", SUGGESTIONS_NO_SCHEDULE)
    }

    @Test
    fun changeNamesIntervalAndNextDueBeforeAndAfter() {
        assertEquals(
            "물주기 주기 7일 → 9일 · 다음 물주기 1월 12일 → 1월 14일",
            suggestionChange(suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9), today),
        )
        assertEquals(
            "비료 주기 30일 → 60일 · 다음 비료 1월 12일 → 1월 14일",
            suggestionChange(suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, 60), today),
        )
        assertEquals(
            "분갈이 주기 365일 → 274일 · 다음 분갈이 1월 12일 → 1월 14일",
            suggestionChange(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 365, 274), today),
        )
    }

    @Test
    fun cs1Reasons() {
        val spring = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9)
        assertEquals("물 줄 날이 됐는데 흙이 아직 축축해요. 흙이 마르는 것보다 주기가 짧다는 뜻이라 주기를 1/4만큼 늘려요.", suggestionReason(spring))
        val summer = spring.copy(basis = SuggestionBasis.SoilStillWet(Season.SUMMER))
        assertEquals("물 줄 날이 됐는데 흙이 아직 축축해요. 흙이 마르는 것보다 주기가 짧다는 뜻이라 주기를 1/4만큼 늘려요.", suggestionReason(summer))
        val winter = spring.copy(basis = SuggestionBasis.SoilStillWet(Season.WINTER), intervalDays = 10)
        assertEquals("물 줄 날이 됐는데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 더디게 말라 주기를 1/3만큼 늘려요.", suggestionReason(winter))
    }

    @Test
    fun cs2Reasons() {
        val spring = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilDryEarly(5, Season.SPRING), 7, 5)
        assertEquals(
            "다음 물주기까지 5일 남았는데 흙이 벌써 말랐어요. 흙이 마르는 것보다 주기가 길다는 뜻이라 주기를 1/4만큼 줄여요.",
            suggestionReason(spring),
        )
        val winter = spring.copy(basis = SuggestionBasis.SoilDryEarly(2, Season.WINTER))
        assertEquals(
            "다음 물주기까지 2일 남았는데 흙이 벌써 말랐어요. 흙이 마르는 것보다 주기가 길다는 뜻이라 주기를 1/4만큼 줄여요.",
            suggestionReason(winter),
        )
        val summer = spring.copy(basis = SuggestionBasis.SoilDryEarly(5, Season.SUMMER), intervalDays = 4)
        assertEquals(
            "다음 물주기까지 5일 남았는데 흙이 벌써 말랐어요. 여름(6~8월)에는 흙이 빨리 말라 주기를 1/3만큼 줄여요.",
            suggestionReason(summer),
        )
    }

    @Test
    fun cs3ReasonsNameTheKindTheGapsAndTheNewInterval() {
        val watering = suggestion(ScheduleKind.WATERING, SuggestionBasis.LateCompletions(listOf(10, 11), 2), 7, 10)
        assertEquals(
            "최근 물주기 완료 3번의 간격이 10일, 11일로 두 번 모두 주기 7일보다 2일 이상 길었어요. 실제로 하는 간격에 맞춰 주기를 10일로 늘려요.",
            suggestionReason(watering),
        )
        val fertilizing = suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.LateCompletions(listOf(40, 38), 8), 30, 38)
        assertEquals(
            "최근 비료 완료 3번의 간격이 40일, 38일로 두 번 모두 주기 30일보다 8일 이상 길었어요. 실제로 하는 간격에 맞춰 주기를 38일로 늘려요.",
            suggestionReason(fertilizing),
        )
        val repotting = suggestion(ScheduleKind.REPOTTING, SuggestionBasis.LateCompletions(listOf(1200, 1300), 25), 100, 1095)
        assertEquals(
            "최근 분갈이 완료 3번의 간격이 1200일, 1300일로 두 번 모두 주기 100일보다 25일 이상 길었어요. 실제로 하는 간격에 맞춰 주기를 1095일로 늘려요.",
            suggestionReason(repotting),
        )
    }

    @Test
    fun cs4AndCs5Reasons() {
        assertEquals(
            "겨울(12~2월)에는 식물이 거의 자라지 않아 비료를 덜 줘요. 주기가 60일보다 짧아 60일로 늘려요. 봄이 되면 비료 일정 수정에서 다시 줄일 수 있어요.",
            suggestionReason(suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, 60)),
        )
        assertEquals(
            "흙이 굳어 물이 잘 빠지지 않으면 분갈이할 때가 가까워졌다는 신호예요. 주기를 1/4만큼 줄여 다음 분갈이를 앞당겨요.",
            suggestionReason(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, 9)),
        )
    }

    @Test
    fun resultMessagesNameTheKind() {
        val watering = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9)
        assertEquals("물주기 주기를 9일로 바꿨어요. 다음 물주기 1월 14일.", suggestionApprovedMessage(watering, today))
        assertEquals(
            "분갈이 주기를 9일로 바꿨어요. 다음 분갈이 1월 14일.",
            suggestionApprovedMessage(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, 9), today),
        )
        assertEquals(
            listOf("제안을 거절했어요. 물주기 일정은 그대로예요.", "제안을 거절했어요. 비료 일정은 그대로예요.", "제안을 거절했어요. 분갈이 일정은 그대로예요."),
            ScheduleKind.entries.map(::suggestionRejectedMessage),
        )
        assertEquals(
            listOf(
                "그 사이 물주기 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요.",
                "그 사이 비료 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요.",
                "그 사이 분갈이 일정이 바뀌어 적용하지 않았어요. 다시 확인해 주세요.",
            ),
            ScheduleKind.entries.map(::suggestionStaleMessage),
        )
    }
}
