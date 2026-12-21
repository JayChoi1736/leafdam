package app.leafdam.schedule

import app.leafdam.data.CareCompletion
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate

/** docs/care-suggestions.md as a table: every rule firing, each boundary just not firing, the next due date, and that applying a suggestion settles it. */
class CycleSuggestionsTest {
    private val winter = LocalDate(2027, 1, 12).toEpochDays() // 20830
    private val spring = LocalDate(2027, 4, 10).toEpochDays()
    private val summer = LocalDate(2027, 7, 10).toEpochDays()
    private val autumn = LocalDate(2027, 10, 10).toEpochDays()
    private val day = 86_400_000L

    private fun date(year: Int, month: Int, dayOfMonth: Int) = LocalDate(year, month, dayOfMonth).toEpochDays()

    private fun water(n: Int, due: Long) = WateringSchedule(1, n, due)

    private fun fertilizing(n: Int, due: Long) = CareSchedule(1, CareType.FERTILIZING, n, due)

    private fun repotting(n: Int, due: Long) = CareSchedule(1, CareType.REPOTTING, n, due)

    /** A watering completion recorded on [recorded] that set its next due date [n] days later. */
    private fun watered(
        id: String,
        recorded: Long,
        n: Int = 7,
        at: Long = recorded * day,
        kind: WateringEventKind = WateringEventKind.COMPLETED,
        closedDue: Long? = recorded - 1,
        dueAfter: Long? = recorded + n,
        date: RecordedDate = RecordedDate.Fixed(recorded, "Asia/Seoul"),
        canceled: Long? = null,
    ) = WateringEvent(id, 1, kind, at, date, closedDue, dueAfter, canceled)

    private fun cared(
        id: String,
        type: CareType,
        recorded: Long,
        n: Int,
        at: Long = recorded * day,
        canceled: Long? = null,
    ) = CareCompletion(id, 1, type, at, RecordedDate.Fixed(recorded, "Asia/Seoul"), recorded - 1, recorded + n, canceled)

    /** Completions of watering on [first] and then after each of [gaps] days, every one made under interval [n]. */
    private fun wateredEvery(first: Long, vararg gaps: Int, n: Int = 7): List<WateringEvent> {
        var at = first
        return listOf(watered("w0", at, n)) + gaps.mapIndexed { i, gap ->
            at += gap
            watered("w${i + 1}", at, n)
        }
    }

    private fun caredEvery(type: CareType, n: Int, first: Long, vararg gaps: Int): List<CareCompletion> {
        var at = first
        return listOf(cared("c0", type, at, n)) + gaps.mapIndexed { i, gap ->
            at += gap
            cared("c${i + 1}", type, at, n)
        }
    }

    private fun suggest(
        today: Long,
        soil: SoilState = SoilState.MOIST,
        watering: WateringSchedule? = null,
        wateringHistory: List<WateringEvent> = emptyList(),
        care: List<CareSchedule> = emptyList(),
        careHistory: List<CareCompletion> = emptyList(),
    ) = cycleSuggestions(today, soil, watering, wateringHistory, care, careHistory)

    private fun wateringChange(basis: SuggestionBasis, n: Int, due: Long, newN: Int, newDue: Long) =
        CycleSuggestion(ScheduleKind.WATERING, basis, n, due, newN, newDue)

    // --- seasons ---

    @Test
    fun seasonsFollowTheMonthOfTheDate() {
        val expected = listOf(
            date(2027, 1, 1) to Season.WINTER,
            date(2027, 2, 28) to Season.WINTER,
            date(2028, 2, 29) to Season.WINTER,
            date(2027, 3, 1) to Season.SPRING,
            date(2028, 3, 1) to Season.SPRING,
            date(2027, 5, 31) to Season.SPRING,
            date(2027, 6, 1) to Season.SUMMER,
            date(2027, 8, 31) to Season.SUMMER,
            date(2027, 9, 1) to Season.AUTUMN,
            date(2027, 11, 30) to Season.AUTUMN,
            date(2027, 12, 1) to Season.WINTER,
            date(2027, 12, 31) to Season.WINTER,
            0L to Season.WINTER, // 1970-01-01
        )
        assertEquals(expected.map { it.second }, expected.map { seasonOf(it.first) })
        assertEquals(20830L, winter)
    }

    @Test
    fun scheduleKindsKnowTheirCareTypeAndLongestInterval() {
        assertEquals(listOf(null, CareType.FERTILIZING, CareType.REPOTTING), ScheduleKind.entries.map { it.careType })
        assertEquals(listOf(365, 365, 1095), ScheduleKind.entries.map { it.maxIntervalDays })
        assertEquals(listOf("CS-1", "CS-2", "CS-3", "CS-4", "CS-5"), listOf(
            SuggestionBasis.SoilStillWet(Season.SPRING), SuggestionBasis.SoilDryEarly(2, Season.SPRING),
            SuggestionBasis.LateCompletions(listOf(9, 9), 2), SuggestionBasis.WinterFertilizing, SuggestionBasis.CompactedSoil,
        ).map { it.rule })
    }

    // --- CS-1 ---

    @Test
    fun cs1WetSoilOnTheDueDayLengthensByAQuarter() {
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.SPRING), 7, spring, 9, spring + 2)),
            suggest(spring, SoilState.WET, water(7, spring)),
        )
    }

    @Test
    fun cs1OverdueCountsAndMovesTheDueDateByTheSameDays() {
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.AUTUMN), 7, autumn - 3, 9, autumn - 1)),
            suggest(autumn, SoilState.WET, water(7, autumn - 3)),
        )
    }

    @Test
    fun cs1DueTomorrowIsNotYet() {
        assertEquals(emptyList(), suggest(spring, SoilState.WET, water(7, spring + 1)))
    }

    @Test
    fun cs1WinterLengthensByAThird() {
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.WINTER), 7, winter, 10, winter + 3)),
            suggest(winter, SoilState.WET, water(7, winter)),
        )
        // The season is the one of today, not of the due date.
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.SPRING), 7, date(2027, 2, 20), 9, date(2027, 2, 22))),
            suggest(date(2027, 3, 1), SoilState.WET, water(7, date(2027, 2, 20))),
        )
    }

    @Test
    fun cs1RoundsUpAndSummerUsesAQuarter() {
        val results = listOf(
            suggest(spring, SoilState.WET, water(1, spring)), // 1 + ceil(1/4)
            suggest(spring, SoilState.WET, water(4, spring)), // 4 + 1
            suggest(spring, SoilState.WET, water(5, spring)), // 5 + 2
            suggest(summer, SoilState.WET, water(30, summer)), // 30 + 8
            suggest(winter, SoilState.WET, water(3, winter)), // 3 + 1
            suggest(winter, SoilState.WET, water(4, winter)), // 4 + 2
        )
        assertEquals(listOf(2, 5, 7, 38, 4, 6), results.map { it.single().intervalDays })
        assertEquals(listOf(spring + 1, spring + 1, spring + 2, summer + 8, winter + 1, winter + 2), results.map { it.single().nextDueEpochDay })
    }

    @Test
    fun cs1StopsAt365() {
        assertEquals(emptyList(), suggest(spring, SoilState.WET, water(365, spring)), "already at the cap: nothing to change")
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.SPRING), 364, spring, 365, spring + 1)),
            suggest(spring, SoilState.WET, water(364, spring)),
        )
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.SPRING), 300, spring, 365, spring + 65)),
            suggest(spring, SoilState.WET, water(300, spring)),
        )
    }

    @Test
    fun cs1NeedsWetSoil() {
        for (soil in listOf(SoilState.DRY, SoilState.MOIST, SoilState.COMPACTED)) {
            assertEquals(emptyList(), suggest(spring, soil, water(7, spring)), soil.name)
        }
    }

    // --- CS-2 ---

    @Test
    fun cs2DrySoilTwoDaysBeforeTheDueDayShortensByAQuarter() {
        // due' = max(due - 2, today) = today
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilDryEarly(2, Season.SPRING), 7, spring + 2, 5, spring)),
            suggest(spring, SoilState.DRY, water(7, spring + 2)),
        )
    }

    @Test
    fun cs2OneDayBeforeTheDueDayIsNotYet() {
        assertEquals(emptyList(), suggest(spring, SoilState.DRY, water(7, spring + 1)))
        assertEquals(emptyList(), suggest(spring, SoilState.DRY, water(7, spring)))
        assertEquals(emptyList(), suggest(spring, SoilState.DRY, water(7, spring - 4)))
    }

    @Test
    fun cs2MovesTheDueDateEarlierButNeverBeforeToday() {
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilDryEarly(10, Season.SPRING), 20, spring + 10, 15, spring + 5)),
            suggest(spring, SoilState.DRY, water(20, spring + 10)),
        )
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilDryEarly(2, Season.SPRING), 20, spring + 2, 15, spring)),
            suggest(spring, SoilState.DRY, water(20, spring + 2)),
            "due - 5 would be before today",
        )
    }

    @Test
    fun cs2SummerShortensByAThirdTheOtherSeasonsByAQuarter() {
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilDryEarly(5, Season.SUMMER), 7, summer + 5, 4, summer + 2)),
            suggest(summer, SoilState.DRY, water(7, summer + 5)),
        )
        val others = listOf(
            suggest(winter, SoilState.DRY, water(7, winter + 10)),
            suggest(spring, SoilState.DRY, water(7, spring + 10)),
            suggest(autumn, SoilState.DRY, water(7, autumn + 10)),
        )
        assertEquals(listOf(5, 5, 5), others.map { it.single().intervalDays })
        assertEquals(listOf(winter + 8, spring + 8, autumn + 8), others.map { it.single().nextDueEpochDay })
        assertEquals(listOf(Season.WINTER, Season.SPRING, Season.AUTUMN), others.map { (it.single().basis as SuggestionBasis.SoilDryEarly).season })
    }

    @Test
    fun cs2RoundsUpAndStopsAtOne() {
        val results = listOf(
            suggest(spring, SoilState.DRY, water(2, spring + 5)), // 2 - ceil(2/4)
            suggest(spring, SoilState.DRY, water(5, spring + 5)), // 5 - 2
            suggest(summer, SoilState.DRY, water(2, summer + 5)), // 2 - ceil(2/3)
            suggest(summer, SoilState.DRY, water(3, summer + 5)), // 3 - 1
            suggest(summer, SoilState.DRY, water(10, summer + 5)), // 10 - 4
        )
        assertEquals(listOf(1, 3, 1, 2, 6), results.map { it.single().intervalDays })
        assertEquals(emptyList(), suggest(spring, SoilState.DRY, water(1, spring + 5)), "n = 1: stays 1")
        assertEquals(emptyList(), suggest(summer, SoilState.DRY, water(1, summer + 5)), "n = 1: stays 1")
    }

    @Test
    fun cs2NeedsDrySoil() {
        for (soil in listOf(SoilState.WET, SoilState.MOIST, SoilState.COMPACTED)) {
            assertEquals(emptyList(), suggest(spring, soil, water(7, spring + 5)), soil.name)
        }
    }

    // --- CS-4 ---

    @Test
    fun cs4WinterFertilizingUnderSixtyDaysBecomesSixty() {
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, winter + 5, 60, winter + 35)),
            suggest(winter, care = listOf(fertilizing(30, winter + 5))),
        )
        assertEquals(60, suggest(winter, care = listOf(fertilizing(59, winter))).single().intervalDays)
        assertEquals(winter + 59, suggest(winter, care = listOf(fertilizing(1, winter))).single().nextDueEpochDay)
        assertEquals(emptyList(), suggest(winter, care = listOf(fertilizing(60, winter))))
        assertEquals(emptyList(), suggest(winter, care = listOf(fertilizing(90, winter))))
    }

    @Test
    fun cs4OnlyInWinterAndWhateverTheSoilIs() {
        for (today in listOf(date(2027, 3, 1), spring, summer, date(2027, 11, 30))) {
            assertEquals(emptyList(), suggest(today, care = listOf(fertilizing(30, today))), today.toString())
        }
        for (today in listOf(date(2027, 12, 1), date(2028, 2, 29))) {
            assertEquals(60, suggest(today, care = listOf(fertilizing(30, today))).single().intervalDays, today.toString())
        }
        for (soil in SoilState.entries) {
            assertEquals(60, suggest(winter, soil, care = listOf(fertilizing(30, winter))).single().intervalDays, soil.name)
        }
    }

    @Test
    fun cs4LeavesRepottingAlone() {
        assertEquals(emptyList(), suggest(winter, care = listOf(repotting(30, winter))))
    }

    // --- CS-5 ---

    @Test
    fun cs5CompactedSoilBeforeTheDueDayShortensRepottingByAQuarter() {
        // due - 3 would be before today: the due date stays on today.
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, spring + 1, 9, spring)),
            suggest(spring, SoilState.COMPACTED, care = listOf(repotting(12, spring + 1))),
        )
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, spring + 30, 9, spring + 27)),
            suggest(spring, SoilState.COMPACTED, care = listOf(repotting(12, spring + 30))),
        )
        assertEquals(821, suggest(spring, SoilState.COMPACTED, care = listOf(repotting(1095, spring + 1))).single().intervalDays)
    }

    @Test
    fun cs5DueTodayOrOverdueOrAnotherSoilIsNotYet() {
        assertEquals(emptyList(), suggest(spring, SoilState.COMPACTED, care = listOf(repotting(12, spring))))
        assertEquals(emptyList(), suggest(spring, SoilState.COMPACTED, care = listOf(repotting(12, spring - 5))))
        for (soil in listOf(SoilState.DRY, SoilState.MOIST, SoilState.WET)) {
            assertEquals(emptyList(), suggest(spring, soil, care = listOf(repotting(12, spring + 1))), soil.name)
        }
    }

    @Test
    fun cs5StopsAtOne() {
        assertEquals(emptyList(), suggest(spring, SoilState.COMPACTED, care = listOf(repotting(1, spring + 1))))
        assertEquals(1, suggest(spring, SoilState.COMPACTED, care = listOf(repotting(2, spring + 1))).single().intervalDays)
    }

    @Test
    fun cs5LeavesFertilizingAndWateringAlone() {
        assertEquals(emptyList(), suggest(spring, SoilState.COMPACTED, water(7, spring + 3), care = listOf(fertilizing(30, spring + 3))))
    }

    // --- CS-3 ---

    private val wateringStart = spring - 40

    @Test
    fun cs3ThreeCompletionsEachGapExactlyTheThresholdLengthenToTheGap() {
        // n = 7: threshold 7 + max(2, ceil(7/4)) = 9.
        val history = wateredEvery(wateringStart, 9, 9)
        assertEquals(
            listOf(wateringChange(SuggestionBasis.LateCompletions(listOf(9, 9), 2), 7, spring + 3, 9, spring + 5)),
            suggest(spring, watering = water(7, spring + 3), wateringHistory = history),
        )
    }

    @Test
    fun cs3OneDayUnderTheThresholdInEitherGapIsNothing() {
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(wateringStart, 9, 8)))
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(wateringStart, 8, 9)))
    }

    @Test
    fun cs3TakesTheShorterGapInEitherOrder() {
        val older = suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(wateringStart, 10, 11))
        assertEquals(listOf(wateringChange(SuggestionBasis.LateCompletions(listOf(10, 11), 2), 7, spring + 3, 10, spring + 6)), older)
        val newer = suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(wateringStart, 11, 10))
        assertEquals(listOf(wateringChange(SuggestionBasis.LateCompletions(listOf(11, 10), 2), 7, spring + 3, 10, spring + 6)), newer)
    }

    @Test
    fun cs3ThresholdGrowsWithTheInterval() {
        // n = 30: 30 + 8; n = 1: 1 + 2; n = 8: 8 + 2; n = 9: 9 + 3.
        val cases = listOf(30 to 38, 1 to 3, 8 to 10, 9 to 12)
        for ((n, threshold) in cases) {
            assertEquals(
                threshold,
                suggest(spring, watering = water(n, spring + 3), wateringHistory = wateredEvery(wateringStart, threshold, threshold, n = n))
                    .single().intervalDays,
                "n=$n at the threshold",
            )
            assertEquals(
                emptyList(),
                suggest(spring, watering = water(n, spring + 3), wateringHistory = wateredEvery(wateringStart, threshold, threshold - 1, n = n)),
                "n=$n one day under",
            )
        }
    }

    @Test
    fun cs3NeedsThreeCompletionsOnThreeDays() {
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(wateringStart, 12)))
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3)))
    }

    @Test
    fun cs3OnlyTheLatestThreeDaysCount() {
        val history = wateredEvery(wateringStart, 3, 9, 9) // 3, 9, 9: the first gap is not in the latest three
        assertEquals(9, suggest(spring, watering = water(7, spring + 3), wateringHistory = history).single().intervalDays)
        val lateThenShort = wateredEvery(wateringStart, 9, 9, 3) // the latest three have gaps 9 and 3
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = lateThenShort))
    }

    @Test
    fun cs3ACanceledCompletionIsIgnored() {
        val three = wateredEvery(wateringStart, 9, 9)
        val newest = three.last().recordedDate.let { (it as RecordedDate.Fixed).epochDay }
        val canceledLater = three + watered("w-canceled", newest + 2, canceled = 1)
        assertEquals(9, suggest(spring, watering = water(7, spring + 3), wateringHistory = canceledLater).single().intervalDays)
        val oneCanceled = three.dropLast(1) + three.last().copy(canceledAtEpochMillis = 1)
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = oneCanceled))
    }

    @Test
    fun cs3SeveralCompletionsOnOneDayCountOnce() {
        val three = wateredEvery(wateringStart, 9, 9)
        val middle = (three[1].recordedDate as RecordedDate.Fixed).epochDay
        val twiceOnMiddleDay = three + watered("w-again", middle, at = three[1].occurredAtEpochMillis - 1000)
        assertEquals(9, suggest(spring, watering = water(7, spring + 3), wateringHistory = twiceOnMiddleDay).single().intervalDays)
        // Two completions on each of two days are still two days.
        val twoDays = wateredEvery(wateringStart, 9) + listOf(
            watered("a", wateringStart, at = wateringStart * day + 1000),
            watered("b", wateringStart + 9, at = (wateringStart + 9) * day + 1000),
        )
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = twoDays))
    }

    @Test
    fun cs3TheLatestCompletionOfADaySetsItsDueDate() {
        val three = wateredEvery(wateringStart, 9, 9)
        val middle = (three[1].recordedDate as RecordedDate.Fixed).epochDay
        // An earlier one that day was made under another interval: the later one counts.
        val earlierOtherInterval = three + watered("w-early", middle, n = 14, at = three[1].occurredAtEpochMillis - 1000)
        assertEquals(9, suggest(spring, watering = water(7, spring + 3), wateringHistory = earlierOtherInterval).single().intervalDays)
        // A later one that day made under another interval breaks it.
        val laterOtherInterval = three + watered("w-late", middle, n = 14, at = three[1].occurredAtEpochMillis + 1000)
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = laterOtherInterval))
    }

    @Test
    fun cs3ACompletionMadeUnderAnotherIntervalBreaksTheEvidence() {
        val three = wateredEvery(wateringStart, 9, 9)
        for (index in 0..2) {
            val broken = three.mapIndexed { i, e -> if (i == index) e.copy(dueAfterEpochDay = e.dueAfterEpochDay!! + 7) else e }
            assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = broken), "completion $index")
        }
        // The interval now differs from the one the three were made under (it was changed).
        assertEquals(emptyList(), suggest(spring, watering = water(10, spring + 3), wateringHistory = three))
        // An older completion beyond the latest three does not matter.
        val withOldOther = listOf(watered("w-old", wateringStart - 20, n = 14)) + three
        assertEquals(9, suggest(spring, watering = water(7, spring + 3), wateringHistory = withOldOther).single().intervalDays)
    }

    @Test
    fun cs3WateringSnoozesSkipsAndLegacyEventsAreIgnored() {
        val three = wateredEvery(wateringStart, 9, 9)
        val newest = (three.last().recordedDate as RecordedDate.Fixed).epochDay
        val noise = listOf(
            watered("snooze", newest + 1, kind = WateringEventKind.SNOOZED),
            watered("skip", newest + 2, kind = WateringEventKind.SKIPPED),
            // Recorded before V7: no closed or set due date.
            watered("old-1", newest + 3, closedDue = null, dueAfter = null),
            watered("old-2", newest + 4, closedDue = null, dueAfter = null, date = RecordedDate.Legacy),
        )
        assertEquals(
            listOf(wateringChange(SuggestionBasis.LateCompletions(listOf(9, 9), 2), 7, spring + 3, 9, spring + 5)),
            suggest(spring, watering = water(7, spring + 3), wateringHistory = three + noise),
        )
        // A legacy completion cannot stand in for a missing one.
        val twoAndLegacy = three.drop(1) + watered("old-3", wateringStart, closedDue = null, dueAfter = null)
        assertEquals(emptyList(), suggest(spring, watering = water(7, spring + 3), wateringHistory = twoAndLegacy))
    }

    @Test
    fun cs3WateringStopsAt365() {
        assertEquals(365, suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(spring - 1000, 400, 500)).single().intervalDays)
        assertEquals(
            spring + 3 + 358,
            suggest(spring, watering = water(7, spring + 3), wateringHistory = wateredEvery(spring - 1000, 400, 500)).single().nextDueEpochDay,
        )
    }

    @Test
    fun cs3FertilizingAndRepottingUseTheirOwnHistoryAndCaps() {
        val fertilizingHistory = caredEvery(CareType.FERTILIZING, 30, spring - 100, 38, 40)
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.FERTILIZING, SuggestionBasis.LateCompletions(listOf(38, 40), 8), 30, spring + 3, 38, spring + 11)),
            suggest(spring, care = listOf(fertilizing(30, spring + 3)), careHistory = fertilizingHistory),
        )
        assertEquals(
            emptyList(),
            suggest(spring, care = listOf(fertilizing(30, spring + 3)), careHistory = caredEvery(CareType.FERTILIZING, 30, spring - 100, 38, 37)),
            "one day under 30 + 8",
        )
        assertEquals(
            365,
            suggest(spring, care = listOf(fertilizing(30, spring + 3)), careHistory = caredEvery(CareType.FERTILIZING, 30, spring - 1000, 400, 401))
                .single().intervalDays,
        )
        // Repotting: n = 100, threshold 100 + 25; its cap is 1095.
        val repottingNow = repotting(100, spring + 3)
        assertEquals(
            125,
            suggest(spring, care = listOf(repottingNow), careHistory = caredEvery(CareType.REPOTTING, 100, spring - 3000, 125, 130)).single().intervalDays,
        )
        assertEquals(
            emptyList(),
            suggest(spring, care = listOf(repottingNow), careHistory = caredEvery(CareType.REPOTTING, 100, spring - 3000, 125, 124)),
        )
        assertEquals(
            1095,
            suggest(spring, care = listOf(repottingNow), careHistory = caredEvery(CareType.REPOTTING, 100, spring - 4000, 1200, 1300)).single().intervalDays,
        )
        // One kind's completions are no evidence for the other.
        assertEquals(
            emptyList(),
            suggest(spring, care = listOf(fertilizing(30, spring + 3)), careHistory = caredEvery(CareType.REPOTTING, 30, spring - 100, 38, 40)),
        )
    }

    @Test
    fun cs3CareCanceledCompletionsAndSameDayRepeatsFollowTheSameRules() {
        val three = caredEvery(CareType.FERTILIZING, 30, spring - 100, 38, 38)
        val newest = three.last().recordedDate.epochDay
        val schedules = listOf(fertilizing(30, spring + 3))
        assertEquals(
            38,
            suggest(spring, care = schedules, careHistory = three + cared("c-x", CareType.FERTILIZING, newest + 2, 30, canceled = 1))
                .single().intervalDays,
        )
        assertEquals(
            38,
            suggest(spring, care = schedules, careHistory = three + cared("c-y", CareType.FERTILIZING, newest, 30, at = three.last().occurredAtEpochMillis - 5))
                .single().intervalDays,
        )
        assertEquals(
            emptyList(),
            suggest(spring, care = schedules, careHistory = three.dropLast(1) + three.last().copy(canceledAtEpochMillis = 1)),
        )
    }

    // --- priority ---

    @Test
    fun theSoilRuleDecidesBeforeCs3() {
        val late = wateredEvery(wateringStart, 12, 12)
        // Wet and due today: CS-1 (7 -> 9), not CS-3 (7 -> 12).
        assertEquals(
            listOf(wateringChange(SuggestionBasis.SoilStillWet(Season.SPRING), 7, spring, 9, spring + 2)),
            suggest(spring, SoilState.WET, water(7, spring), late),
        )
        // Wet but due tomorrow: CS-1 does not hold, CS-3 does.
        assertEquals(
            listOf(wateringChange(SuggestionBasis.LateCompletions(listOf(12, 12), 2), 7, spring + 1, 12, spring + 6)),
            suggest(spring, SoilState.WET, water(7, spring + 1), late),
        )
        // Dry two days ahead: CS-2 (7 -> 5).
        assertEquals(5, suggest(spring, SoilState.DRY, water(7, spring + 2), late).single().intervalDays)
        // Winter fertilizing: CS-4 (30 -> 60), not CS-3 (30 -> 40).
        val fertilizingLate = caredEvery(CareType.FERTILIZING, 30, winter - 100, 40, 40)
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, winter + 3, 60, winter + 33)),
            suggest(winter, care = listOf(fertilizing(30, winter + 3)), careHistory = fertilizingLate),
        )
        // Compacted soil, repotting not due: CS-5 (100 -> 75), not CS-3.
        val repottingLate = caredEvery(CareType.REPOTTING, 100, spring - 3000, 130, 130)
        assertEquals(
            listOf(CycleSuggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 100, spring + 40, 75, spring + 15)),
            suggest(spring, SoilState.COMPACTED, care = listOf(repotting(100, spring + 40)), careHistory = repottingLate),
        )
        // Compacted soil but repotting due today: CS-5 does not hold, CS-3 does.
        assertEquals(
            130,
            suggest(spring, SoilState.COMPACTED, care = listOf(repotting(100, spring)), careHistory = repottingLate).single().intervalDays,
        )
    }

    @Test
    fun aSoilRuleThatHoldsButChangesNothingStillBlocksCs3() {
        // n = 1, dry, two days ahead: CS-2 holds with 1 -> 1, so there is no suggestion, whatever the history.
        assertEquals(emptyList(), suggest(spring, SoilState.DRY, water(1, spring + 2), wateredEvery(wateringStart, 3, 3, n = 1)))
        assertEquals(
            3,
            suggest(spring, SoilState.MOIST, water(1, spring + 2), wateredEvery(wateringStart, 3, 3, n = 1)).single().intervalDays,
        )
    }

    // --- several kinds, ordering, missing schedules ---

    @Test
    fun oneSuggestionPerKindInKindOrderWhateverTheInputOrder() {
        val result = suggest(
            winter,
            SoilState.WET,
            water(7, winter),
            care = listOf(repotting(12, winter + 1), fertilizing(30, winter)),
        )
        assertEquals(listOf(ScheduleKind.WATERING, ScheduleKind.FERTILIZING), result.map { it.kind })
        val compacted = suggest(winter, SoilState.COMPACTED, water(7, winter), care = listOf(repotting(12, winter + 1), fertilizing(30, winter)))
        assertEquals(listOf(ScheduleKind.FERTILIZING, ScheduleKind.REPOTTING), compacted.map { it.kind })
    }

    @Test
    fun aKindWithoutAScheduleGetsNothingAndHistoryAloneSuggestsNothing() {
        assertEquals(emptyList(), suggest(spring, SoilState.WET, null, wateredEvery(wateringStart, 12, 12)))
        assertEquals(emptyList(), suggest(winter, care = emptyList(), careHistory = caredEvery(CareType.FERTILIZING, 30, winter - 100, 40, 40)))
        assertEquals(
            listOf(ScheduleKind.REPOTTING),
            suggest(spring, care = listOf(repotting(100, spring + 3)), careHistory = caredEvery(CareType.REPOTTING, 100, spring - 3000, 130, 130)).map { it.kind },
        )
    }

    @Test
    fun theOrderOfTheHistoryDoesNotMatter() {
        val history = wateredEvery(wateringStart, 9, 9)
        val expected = suggest(spring, watering = water(7, spring + 3), wateringHistory = history)
        assertEquals(1, expected.size)
        assertEquals(expected, suggest(spring, watering = water(7, spring + 3), wateringHistory = history.reversed()))
        assertEquals(expected, suggest(spring, watering = water(7, spring + 3), wateringHistory = listOf(history[1], history[2], history[0])))
    }

    // --- applying a suggestion settles it ---

    /** Every suggestion of [first], applied to its schedule, is gone when the same history is looked at again with moist soil. */
    private fun assertSettles(
        today: Long,
        soil: SoilState,
        watering: WateringSchedule?,
        wateringHistory: List<WateringEvent>,
        care: List<CareSchedule>,
        careHistory: List<CareCompletion>,
        expectedKinds: List<ScheduleKind>,
    ) {
        val first = cycleSuggestions(today, soil, watering, wateringHistory, care, careHistory)
        assertEquals(expectedKinds, first.map { it.kind })
        val changedWatering = first.firstOrNull { it.kind == ScheduleKind.WATERING }
            ?.let { WateringSchedule(1, it.intervalDays, it.nextDueEpochDay) } ?: watering
        val changedCare = care.map { schedule ->
            first.firstOrNull { it.kind.careType == schedule.type }
                ?.let { schedule.copy(intervalDays = it.intervalDays, nextDueEpochDay = it.nextDueEpochDay) } ?: schedule
        }
        val second = cycleSuggestions(today, SoilState.MOIST, changedWatering, wateringHistory, changedCare, careHistory)
        assertEquals(emptyList(), second.filter { it.kind in expectedKinds }, "after applying ${expectedKinds}")
    }

    @Test
    fun applyingASuggestionLeavesNothingToSuggestAgainForThatKind() {
        // CS-1, CS-2
        assertSettles(spring, SoilState.WET, water(7, spring), emptyList(), emptyList(), emptyList(), listOf(ScheduleKind.WATERING))
        assertSettles(winter, SoilState.WET, water(7, winter - 2), emptyList(), emptyList(), emptyList(), listOf(ScheduleKind.WATERING))
        assertSettles(spring, SoilState.DRY, water(7, spring + 4), emptyList(), emptyList(), emptyList(), listOf(ScheduleKind.WATERING))
        assertSettles(summer, SoilState.DRY, water(7, summer + 2), emptyList(), emptyList(), emptyList(), listOf(ScheduleKind.WATERING))
        // CS-3 for all three kinds, together
        assertSettles(
            spring, SoilState.MOIST, water(7, spring + 3), wateredEvery(wateringStart, 9, 9),
            listOf(fertilizing(30, spring + 3), repotting(100, spring + 3)),
            caredEvery(CareType.FERTILIZING, 30, spring - 100, 38, 38) + caredEvery(CareType.REPOTTING, 100, spring - 3000, 125, 125),
            listOf(ScheduleKind.WATERING, ScheduleKind.FERTILIZING, ScheduleKind.REPOTTING),
        )
        // CS-4, CS-5
        assertSettles(winter, SoilState.MOIST, null, emptyList(), listOf(fertilizing(30, winter)), emptyList(), listOf(ScheduleKind.FERTILIZING))
        assertSettles(spring, SoilState.COMPACTED, null, emptyList(), listOf(repotting(12, spring + 5)), emptyList(), listOf(ScheduleKind.REPOTTING))
    }

    @Test
    fun aSuggestionKeepsWhatItWasComputedFrom() {
        val s = suggest(spring, SoilState.WET, water(7, spring - 3)).single()
        assertEquals(7, s.fromIntervalDays)
        assertEquals(spring - 3, s.fromNextDueEpochDay)
        assertTrue(s.basis is SuggestionBasis.SoilStillWet)
        assertEquals("CS-1", s.basis.rule)
    }
}
