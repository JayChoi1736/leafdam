package app.leafdam.schedule

import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

// WD-2: history shows the device's local date at the moment of recording, fixed afterwards.
// Instants follow docs/watering-date-timezone-rules.md TZ-03, DS-01 and DS-02.
class RecordedDateTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")
    private val newYork = TimeZone.of("America/New_York")

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun utc(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()

    private fun recorded(kind: WateringEventKind, isoInstant: String, zone: TimeZone): WateringEvent {
        val at = utc(isoInstant)
        return WateringEvent("e-$kind", 1, kind, at, recordedDateAt(at, zone))
    }

    @Test
    fun seoulRecordStaysOnSeoulDateAfterMovingToLosAngelesForEveryKind() {
        // TZ-03: 2027-01-12 08:00 KST is 2027-01-11 15:00 PST.
        assertEquals(day("2027-01-11"), epochDayAt(utc("2027-01-11T23:00:00Z"), losAngeles))
        WateringEventKind.entries.forEach { kind ->
            val event = recorded(kind, "2027-01-11T23:00:00Z", seoul)
            assertEquals(RecordedDate.Fixed(day("2027-01-12"), "Asia/Seoul"), event.recordedDate)
            assertEquals(HistoryDay(day("2027-01-12"), isFixed = true), event.historyDay(losAngeles))
            assertEquals(HistoryDay(day("2027-01-12"), isFixed = true), event.historyDay(seoul))
        }
    }

    @Test
    fun losAngelesRecordStaysOnLosAngelesDateAfterMovingToSeoulForEveryKind() {
        // 2027-01-11 23:00 PST is 2027-01-12 16:00 KST.
        assertEquals(day("2027-01-12"), epochDayAt(utc("2027-01-12T07:00:00Z"), seoul))
        WateringEventKind.entries.forEach { kind ->
            val event = recorded(kind, "2027-01-12T07:00:00Z", losAngeles)
            assertEquals(RecordedDate.Fixed(day("2027-01-11"), "America/Los_Angeles"), event.recordedDate)
            assertEquals(HistoryDay(day("2027-01-11"), isFixed = true), event.historyDay(seoul))
        }
    }

    @Test
    fun springForwardUsesTheZoneRulesNotAFixedOffset() {
        // 2027-03-15 00:30 EDT. A fixed EST offset would give 2027-03-14 23:30.
        val event = recorded(WateringEventKind.SNOOZED, "2027-03-15T04:30:00Z", newYork)
        assertEquals(RecordedDate.Fixed(day("2027-03-15"), "America/New_York"), event.recordedDate)
        assertEquals(HistoryDay(day("2027-03-15"), isFixed = true), event.historyDay(seoul))
    }

    @Test
    fun fallBackRepeatedHourKeepsTwoInstantsOnTheSameDate() {
        // DS-02: 01:30 EDT and 01:30 EST on 2027-11-07 are an hour apart.
        val first = recorded(WateringEventKind.COMPLETED, "2027-11-07T05:30:00Z", newYork)
        val second = recorded(WateringEventKind.SKIPPED, "2027-11-07T06:30:00Z", newYork)
        assertEquals(3_600_000, second.occurredAtEpochMillis - first.occurredAtEpochMillis)
        assertEquals(RecordedDate.Fixed(day("2027-11-07"), "America/New_York"), first.recordedDate)
        assertEquals(RecordedDate.Fixed(day("2027-11-07"), "America/New_York"), second.recordedDate)
    }

    @Test
    fun recordedZoneIdNamesTheSameZoneAgain() {
        val fixed = recordedDateAt(utc("2027-01-11T23:00:00Z"), seoul)
        assertEquals(seoul, TimeZone.of(fixed.zoneId))
    }

    @Test
    fun legacyEventFollowsTheCurrentZoneAndIsNeverShownAsFixed() {
        val legacy = WateringEvent("e1", 1, WateringEventKind.COMPLETED, utc("2027-01-11T23:00:00Z"), RecordedDate.Legacy)
        assertEquals(HistoryDay(day("2027-01-12"), isFixed = false), legacy.historyDay(seoul))
        assertEquals(HistoryDay(day("2027-01-11"), isFixed = false), legacy.historyDay(losAngeles))
    }
}
