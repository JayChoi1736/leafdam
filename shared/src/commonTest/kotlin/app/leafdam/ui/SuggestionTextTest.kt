package app.leafdam.ui

import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.Season
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.SuggestionBasis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.LocalDate

class SuggestionTextTest {
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()

    private fun suggestion(kind: ScheduleKind, basis: SuggestionBasis, from: Int, to: Int) =
        CycleSuggestion(kind, basis, from, jan12, to, jan12 + 2)

    @Test
    fun labels() {
        assertEquals(listOf("물주기", "비료", "분갈이"), ScheduleKind.entries.map(::scheduleKindLabel))
        assertEquals(listOf("말라 있어요", "촉촉해요", "축축해요", "굳어서 물이 잘 안 빠져요"), SoilState.entries.map(::soilLabel))
        assertEquals(listOf("봄", "여름", "가을", "겨울"), Season.entries.map(::seasonLabel))
        assertEquals("흙이 축축해요 · 겨울", suggestionCondition(SoilState.WET, Season.WINTER))
        assertEquals("흙이 굳어서 물이 잘 안 빠져요 · 봄", suggestionCondition(SoilState.COMPACTED, Season.SPRING))
    }

    @Test
    fun fixedSentences() {
        assertEquals("계절과 최근에 돌본 날짜도 함께 살펴요. 제안을 적용하기 전에는 일정이 바뀌지 않아요.", SUGGESTION_INTRO)
        assertEquals("제안은 적용하지 않았어요. 지금 일정을 확인해 주세요.", SUGGESTION_STALE)
    }

    @Test
    fun changeNamesIntervalAndNextDueBeforeAndAfter() {
        val watering = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9)
        assertEquals("7일마다 → 9일마다", intervalChange(watering).drawn)
        assertEquals("이전 7일마다, 변경 후 9일마다", intervalChange(watering).spoken)
        assertEquals("1월 12일 (화) → 1월 14일 (목)", nextDueChange(watering, jan12).drawn)
        assertEquals("이전 1월 12일 (화), 변경 후 1월 14일 (목)", nextDueChange(watering, jan12).spoken)
        assertEquals("30일마다 → 60일마다", intervalChange(suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, 60)).drawn)
        assertEquals("1년마다 → 274일마다", intervalChange(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 365, 274)).drawn)
        assertEquals("2027년 1월 12일 (화) → 2027년 1월 14일 (목)", nextDueChange(watering, jan12 - 30).drawn, "another year is named")
    }

    @Test
    fun cs1Reasons() {
        val spring = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9)
        assertEquals("물 줄 날인데 흙이 아직 축축해요. 흙이 마를 시간을 더 주도록 물 주는 간격을 4분의 1 늘려 보세요.", suggestionReason(spring))
        val summer = spring.copy(basis = SuggestionBasis.SoilStillWet(Season.SUMMER))
        assertEquals("물 줄 날인데 흙이 아직 축축해요. 흙이 마를 시간을 더 주도록 물 주는 간격을 4분의 1 늘려 보세요.", suggestionReason(summer))
        val winter = spring.copy(basis = SuggestionBasis.SoilStillWet(Season.WINTER), intervalDays = 10)
        assertEquals("물 줄 날인데 흙이 아직 축축해요. 겨울(12~2월)에는 흙이 천천히 말라 물 주는 간격을 3분의 1 늘려 보세요.", suggestionReason(winter))
    }

    @Test
    fun cs2Reasons() {
        val spring = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilDryEarly(5, Season.SPRING), 7, 5)
        assertEquals("5일 뒤가 물 줄 날인데 흙이 벌써 말랐어요. 물 주는 간격을 4분의 1 줄여 보세요.", suggestionReason(spring))
        val winter = spring.copy(basis = SuggestionBasis.SoilDryEarly(2, Season.WINTER))
        assertEquals("2일 뒤가 물 줄 날인데 흙이 벌써 말랐어요. 물 주는 간격을 4분의 1 줄여 보세요.", suggestionReason(winter))
        val summer = spring.copy(basis = SuggestionBasis.SoilDryEarly(5, Season.SUMMER), intervalDays = 4)
        assertEquals("5일 뒤가 물 줄 날인데 흙이 벌써 말랐어요. 여름(6~8월)에는 흙이 빨리 말라 물 주는 간격을 3분의 1 줄여 보세요.", suggestionReason(summer))
    }

    @Test
    fun cs3ReasonsNameTheKindTheGapsAndTheNewInterval() {
        val watering = suggestion(ScheduleKind.WATERING, SuggestionBasis.LateCompletions(listOf(10, 11), 2), 7, 10)
        assertEquals(
            "최근 물주기 기록 세 번 사이의 간격은 10일과 11일이었어요. 둘 다 정해 둔 7일보다 2일 이상 길어요. 실제로 돌보는 간격에 맞춰 10일로 늘려 보세요.",
            suggestionReason(watering),
        )
        val fertilizing = suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.LateCompletions(listOf(40, 38), 8), 30, 38)
        assertEquals(
            "최근 비료 기록 세 번 사이의 간격은 40일과 38일이었어요. 둘 다 정해 둔 30일보다 8일 이상 길어요. 실제로 돌보는 간격에 맞춰 38일로 늘려 보세요.",
            suggestionReason(fertilizing),
        )
        val repotting = suggestion(ScheduleKind.REPOTTING, SuggestionBasis.LateCompletions(listOf(1200, 1300), 25), 100, 1095)
        assertEquals(
            "최근 분갈이 기록 세 번 사이의 간격은 1200일과 1300일이었어요. 둘 다 정해 둔 100일보다 25일 이상 길어요. 실제로 돌보는 간격에 맞춰 3년으로 늘려 보세요.",
            suggestionReason(repotting),
        )
    }

    @Test
    fun cs4AndCs5Reasons() {
        assertEquals(
            "겨울(12~2월)에는 식물이 천천히 자라요. 지금보다 비료를 덜 주도록 간격을 60일로 늘려 보세요. 봄이 되면 비료 일정에서 다시 줄일 수 있어요.",
            suggestionReason(suggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, 60)),
        )
        assertEquals(
            "흙이 굳고 물이 잘 안 빠지면 분갈이할 때가 가까워졌다는 뜻이에요. 간격을 4분의 1 줄여 다음 분갈이를 앞당겨 보세요.",
            suggestionReason(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, 9)),
        )
    }

    @Test
    fun resultMessagesNameTheKind() {
        val watering = suggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.SPRING), 7, 9)
        assertEquals("물주기 간격을 9일로 바꿨어요. 다음 예정일은 1월 14일이에요.", suggestionAppliedMessage(watering, jan12))
        assertEquals(
            "분갈이 간격을 9일로 바꿨어요. 다음 예정일은 1월 14일이에요.",
            suggestionAppliedMessage(suggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, 9), jan12),
        )
        assertEquals(
            listOf("물주기 일정은 그대로 뒀어요.", "비료 일정은 그대로 뒀어요.", "분갈이 일정은 그대로 뒀어요."),
            ScheduleKind.entries.map(::suggestionKeptMessage),
        )
        assertEquals(
            listOf("물주기 일정이 먼저 바뀌었어요", "비료 일정이 먼저 바뀌었어요", "분갈이 일정이 먼저 바뀌었어요"),
            ScheduleKind.entries.map(::suggestionStaleTitle),
        )
        assertEquals("60일마다 · 1월 14일 (목)", scheduleNow(ScheduleKind.FERTILIZING, 60, jan12 + 2, jan12))
        assertEquals("2년마다 · 1월 14일 (목)", scheduleNow(ScheduleKind.REPOTTING, 730, jan12 + 2, jan12))
    }
}
