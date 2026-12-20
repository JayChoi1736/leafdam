package app.leafdam

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

// WD-7 (decided: at once). The clock runs on the test scheduler, so "now" is the start instant plus
// virtual time and nothing waits in real time. Instants follow docs/watering-date-timezone-rules.md
// (MN-01: Seoul 2027-01-11 23:59:30 = 14:59:30Z; TZ-01: 2027-01-11T23:00Z is Seoul 01-12, LA 01-11).
@OptIn(ExperimentalCoroutinesApi::class)
class TodayUpdatesTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()
    private fun day(iso: String) = LocalDate.parse(iso).toEpochDays()

    /** Collects [todayUpdates] from [start] on; each emission is paired with its virtual time. */
    private fun TestScope.collect(
        start: String,
        zone: () -> TimeZone,
        changes: Flow<Unit> = emptyFlow(),
    ): List<Pair<Long, Today>> {
        val startMillis = ms(start)
        val clock = AppClock({ startMillis + testScheduler.currentTime }, zone)
        val seen = mutableListOf<Pair<Long, Today>>()
        backgroundScope.launch { todayUpdates(clock, changes).collect { seen += testScheduler.currentTime to it } }
        runCurrent()
        return seen
    }

    @Test
    fun midnightWhileTheScreenStaysOpenGivesTheNewDayExactlyAtMidnight() = runTest {
        val seen = collect("2027-01-11T14:59:30Z", { seoul }) // MN-01: Seoul 01-11 23:59:30
        assertEquals(listOf(0L to Today(day("2027-01-11"), seoul)), seen)

        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, seen.size) // 23:59:59.999: still the 11th

        advanceTimeBy(1)
        runCurrent()
        assertEquals(30_000L to Today(day("2027-01-12"), seoul), seen.last())

        // The next midnight, a whole day later, with checks in between changing nothing.
        advanceTimeBy(24 * 3_600_000L - 1)
        runCurrent()
        assertEquals(2, seen.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(30_000L + 24 * 3_600_000L to Today(day("2027-01-13"), seoul), seen.last())
    }

    @Test
    fun zoneChangeSignalGivesTheNewZonesDayAtOnce() = runTest {
        var zone = seoul
        val changes = MutableSharedFlow<Unit>()
        val seen = collect("2027-01-11T23:00:00Z", { zone }, changes) // TZ-01: Seoul 01-12 08:00
        assertEquals(Today(day("2027-01-12"), seoul), seen.last().second)

        // The same instant in Los Angeles is 01-11 15:00 (WD-1 current zone).
        zone = losAngeles
        changes.emit(Unit)
        runCurrent()
        assertEquals(0L to Today(day("2027-01-11"), losAngeles), seen.last())

        advanceTimeBy(5_000)
        zone = seoul
        changes.emit(Unit)
        runCurrent()
        assertEquals(5_000L to Today(day("2027-01-12"), seoul), seen.last())
        assertEquals(3, seen.size)
    }

    @Test
    fun signalWithNoDayOrZoneChangeEmitsNothing() = runTest {
        val changes = MutableSharedFlow<Unit>()
        val seen = collect("2027-01-11T23:00:00Z", { seoul }, changes)
        repeat(3) { changes.emit(Unit) }
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertEquals(listOf(0L to Today(day("2027-01-12"), seoul)), seen)
    }

    @Test
    fun zoneChangeNobodySignaledShowsWithinOneMinute() = runTest {
        var zone = seoul
        val seen = collect("2027-01-11T23:00:00Z", { zone }) // next Seoul midnight is 16 hours away
        zone = losAngeles
        advanceTimeBy(TODAY_RECHECK_MILLIS - 1)
        runCurrent()
        assertEquals(1, seen.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(TODAY_RECHECK_MILLIS to Today(day("2027-01-11"), losAngeles), seen.last())
    }

    @Test
    fun midnightAfterTheRepeatedHourOfADaylightSavingEnd() = runTest {
        // Sao Paulo 2019-02-16 lasted 25 hours: at 00:00 -02 (02:00Z) clocks went back to 23:00 -03.
        val saoPaulo = TimeZone.of("America/Sao_Paulo")
        val seen = collect("2019-02-17T01:30:00Z", { saoPaulo }) // 02-16 23:30 -02
        assertEquals(Today(day("2019-02-16"), saoPaulo), seen.last().second)

        advanceTimeBy(90 * 60_000L - 1) // 02:59:59.999Z = 02-16 23:59:59.999 -03
        runCurrent()
        assertEquals(1, seen.size)
        advanceTimeBy(1) // 03:00Z = 02-17 00:00 -03
        runCurrent()
        assertEquals(90 * 60_000L to Today(day("2019-02-17"), saoPaulo), seen.last())
    }
}
