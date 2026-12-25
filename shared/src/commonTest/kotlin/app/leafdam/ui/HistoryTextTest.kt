package app.leafdam.ui

import app.leafdam.data.CareCompletion
import app.leafdam.data.CareType
import app.leafdam.data.GrowthRecord
import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

class HistoryTextTest {
    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun ms(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()

    private val seoul = TimeZone.of("Asia/Seoul")

    private fun watering(id: String, at: String, date: String) =
        WateringEvent(id, 1, WateringEventKind.COMPLETED, ms(at), RecordedDate.Fixed(day(date), "Asia/Seoul"))

    private fun care(id: String, type: CareType, at: String, date: String) =
        CareCompletion(id, 1, type, ms(at), RecordedDate.Fixed(day(date), "Asia/Seoul"), day(date), day(date) + 30)

    private fun growth(id: String, date: String, at: String) = GrowthRecord(id, 1, day(date), "새 잎", null, ms(at))

    @Test
    fun theLatestDayComesFirstAndOnOneDayTheLatestRecordWhateverItsKind() {
        val watered = watering("w-2", "2027-01-11T23:00:00Z", "2027-01-12") // 08:00 in Seoul
        val wateredBefore = watering("w-1", "2027-01-09T00:00:00Z", "2027-01-09")
        val fertilized = care("c-2", CareType.FERTILIZING, "2027-01-12T01:00:00Z", "2027-01-12") // 10:00
        val repotted = care("c-1", CareType.REPOTTING, "2027-01-10T00:00:00Z", "2027-01-10")
        val grown = growth("g-2", "2027-01-12", "2027-01-12T00:00:00Z") // 09:00
        // Written last of all, about the earliest day.
        val grownBefore = growth("g-1", "2027-01-08", "2027-01-12T02:00:00Z")

        val entries = historyOf(listOf(watered, wateredBefore), listOf(fertilized, repotted), listOf(grown, grownBefore), seoul)

        assertEquals(
            listOf(
                HistoryEntry.Care(fertilized, 0),
                HistoryEntry.Growth(grown, 0),
                HistoryEntry.Watering(watered, 0, day("2027-01-12"), true),
                HistoryEntry.Care(repotted, 1),
                HistoryEntry.Watering(wateredBefore, 1, day("2027-01-09"), true),
                HistoryEntry.Growth(grownBefore, 1),
            ),
            entries,
        )
        assertEquals(
            listOf(RecordKind.FERTILIZING, RecordKind.GROWTH, RecordKind.WATERING, RecordKind.REPOTTING, RecordKind.WATERING, RecordKind.GROWTH),
            entries.map { it.kind },
        )
        assertEquals(
            listOf("2027-01-12", "2027-01-12", "2027-01-12", "2027-01-10", "2027-01-09", "2027-01-08").map(::day),
            entries.map { it.epochDay },
        )
    }

    @Test
    fun aWateringThatKeptNoDateUsesTheZonesDayAndSaysItIsNotFixed() {
        val legacy = WateringEvent("w-0", 1, WateringEventKind.COMPLETED, ms("2027-01-12T23:00:00Z"), RecordedDate.Legacy)
        val grown = growth("g-1", "2027-01-12", "2027-01-13T00:00:00Z")

        assertEquals(
            listOf(HistoryEntry.Watering(legacy, 0, day("2027-01-13"), false), HistoryEntry.Growth(grown, 0)),
            historyOf(listOf(legacy), emptyList(), listOf(grown), seoul),
        )
        assertEquals(
            listOf(HistoryEntry.Growth(grown, 0), HistoryEntry.Watering(legacy, 0, day("2027-01-12"), false)),
            historyOf(listOf(legacy), emptyList(), listOf(grown), TimeZone.of("America/Los_Angeles")),
        )
    }

    @Test
    fun aMonthNamesItsYearOnlyWhenItIsNotThisOne() {
        val today = day("2027-01-12")
        assertEquals(
            listOf("1월", "12월", "2026년 12월", "2028년 1월"),
            listOf("2027-01-01", "2027-12-31", "2026-12-31", "2028-01-01").map { monthLabel(monthOf(day(it)), today) },
        )
    }

    @Test
    fun titlesSayWhatWasDone() {
        assertEquals(listOf("물 줌", "물주기 미룸", "물주기 건너뜀"), WateringEventKind.entries.map(::wateringTitle))
        assertEquals(listOf("비료 줌", "분갈이함"), CareType.entries.map(::careTitle))
        assertEquals(listOf("물주기", "비료", "분갈이", "성장"), RecordKind.entries.map { it.label })
        assertEquals("물주기 취소", canceledTitle(RecordKind.WATERING))
        assertEquals("‘비료 줌’ 기록을 취소했어요", canceledNote(careTitle(CareType.FERTILIZING)))
    }
}
