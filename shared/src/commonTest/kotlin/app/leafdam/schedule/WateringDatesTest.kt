package app.leafdam.schedule

import app.leafdam.data.WateringSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

// Case IDs and expected values come from docs/watering-date-timezone-rules.md section 6,
// with WD-1 = current device zone and WD-3 = action day + interval.
class WateringDatesTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")
    private val newYork = TimeZone.of("America/New_York")
    private val santiago = TimeZone.of("America/Santiago")
    private val pagoPago = TimeZone.of("Pacific/Pago_Pago")
    private val kiritimati = TimeZone.of("Pacific/Kiritimati")

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun utc(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()
    private fun schedule(intervalDays: Int, due: String) = WateringSchedule(1, intervalDays, day(due))
    private fun today(isoInstant: String, zone: TimeZone) = epochDayAt(utc(isoInstant), zone)

    @Test
    fun storedEpochDaysMatchSpec() {
        assertEquals(20829, day("2027-01-11"))
        assertEquals(20830, day("2027-01-12"))
        assertEquals(20831, day("2027-01-13"))
        assertEquals(20891, day("2027-03-14"))
        assertEquals(21129, day("2027-11-07"))
    }

    @Test
    fun tz01MovingWestPutsTodayBackADay() {
        val p1 = schedule(3, "2027-01-12")
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(today("2027-01-11T23:00:00Z", seoul)))
        assertEquals(DueStatus.UPCOMING, p1.dueStatus(today("2027-01-11T23:00:00Z", losAngeles)))
        assertEquals(DueStatus.UPCOMING, p1.dueStatus(today("2027-01-12T07:59:59.999Z", losAngeles)))
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(today("2027-01-12T08:00:00Z", losAngeles)))
    }

    @Test
    fun tz02aMovingEastPutsTodayForwardADay() {
        val p1 = schedule(3, "2027-01-12")
        assertEquals(DueStatus.UPCOMING, p1.dueStatus(today("2027-01-12T04:00:00Z", losAngeles)))
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(today("2027-01-12T04:00:00Z", seoul)))
    }

    @Test
    fun tz02bSkippedLocalDateLeavesTheWateringOpenAndOverdue() {
        val p1 = schedule(3, "2027-01-11")
        assertEquals(day("2027-01-10"), today("2027-01-11T10:30:00Z", pagoPago))
        assertEquals(day("2027-01-12"), today("2027-01-11T10:30:00Z", kiritimati))
        assertEquals(DueStatus.OVERDUE, p1.dueStatus(today("2027-01-11T10:30:00Z", kiritimati)))
        assertEquals(false, p1.isInTodayList(today("2027-01-11T10:30:00Z", pagoPago)))
        assertEquals(true, p1.isInTodayList(today("2027-01-11T10:30:00Z", kiritimati)))
        assertEquals(day("2027-01-11"), p1.nextDueEpochDay)
    }

    @Test
    fun tz03CompletedInSeoulStaysClosedAfterMovingToLosAngeles() {
        val p1 = schedule(3, "2027-01-12")
        val actionDay = epochDayAt(utc("2027-01-11T23:00:00Z"), seoul)
        assertEquals(day("2027-01-12"), actionDay)
        val next = p1.nextDueAfterCompletion(actionDay)
        assertEquals(20833, next)
        val closed = p1.copy(nextDueEpochDay = next)
        assertEquals(DueStatus.UPCOMING, closed.dueStatus(today("2027-01-11T23:00:00Z", losAngeles)))
    }

    @Test
    fun mn01TodayStartsAtLocalMidnightNotUtcMidnight() {
        val p1 = schedule(3, "2027-01-12")
        assertEquals(DueStatus.UPCOMING, p1.dueStatus(today("2027-01-11T14:59:30Z", seoul)))
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(today("2027-01-11T15:00:00Z", seoul)))
    }

    @Test
    fun mn02CompletionJustBeforeMidnightCountsForThatDay() {
        val p1 = schedule(3, "2027-01-12")
        val actionDay = epochDayAt(utc("2027-01-12T14:59:59.999Z"), seoul)
        assertEquals(day("2027-01-12"), actionDay)
        val closed = p1.copy(nextDueEpochDay = p1.nextDueAfterCompletion(actionDay))
        assertEquals(day("2027-01-15"), closed.nextDueEpochDay)
        assertEquals(DueStatus.UPCOMING, closed.dueStatus(day("2027-01-12")))
        assertEquals(DueStatus.UPCOMING, closed.dueStatus(day("2027-01-13")))
    }

    @Test
    fun mn02CompletionAtMidnightIsLateAndCountsFromTheActionDay() {
        val p1 = schedule(3, "2027-01-12")
        val actionDay = epochDayAt(utc("2027-01-12T15:00:00Z"), seoul)
        assertEquals(day("2027-01-13"), actionDay)
        assertEquals(DueStatus.OVERDUE, p1.dueStatus(actionDay))
        assertEquals(true, p1.isInTodayList(actionDay))
        val closed = p1.copy(nextDueEpochDay = p1.nextDueAfterCompletion(actionDay))
        assertEquals(day("2027-01-16"), closed.nextDueEpochDay)
        assertEquals(false, closed.isInTodayList(day("2027-01-13")))
        assertEquals(DueStatus.UPCOMING, closed.dueStatus(day("2027-01-13")))
    }

    @Test
    fun mn03PassingMidnightOnlyMakesTheWateringOverdue() {
        val p1 = schedule(3, "2027-01-12")
        assertEquals(DueStatus.OVERDUE, p1.dueStatus(today("2027-01-12T15:00:01Z", seoul)))
        assertEquals(true, p1.isInTodayList(today("2027-01-12T15:00:01Z", seoul)))
        assertEquals(true, p1.isInTodayList(day("2027-01-20")))
        assertEquals(day("2027-01-12"), p1.nextDueEpochDay)
    }

    @Test
    fun mn04SnoozingAnOverdueWateringMovesItToTheDayAfterTheActionDay() {
        val p1 = schedule(3, "2027-01-10")
        val actionDay = epochDayAt(utc("2027-01-12T14:58:00Z"), seoul)
        assertEquals(day("2027-01-12"), actionDay)
        assertEquals(true, p1.isInTodayList(actionDay))
        val snoozed = p1.copy(nextDueEpochDay = nextDueAfterSnooze(actionDay))
        assertEquals(day("2027-01-13"), snoozed.nextDueEpochDay)
        assertEquals(false, snoozed.isInTodayList(actionDay))
        assertEquals(DueStatus.UPCOMING, snoozed.dueStatus(today("2027-01-12T14:59:00Z", seoul)))
        assertEquals(DueStatus.DUE_TODAY, snoozed.dueStatus(today("2027-01-12T15:00:00Z", seoul)))
    }

    @Test
    fun mn05SkippingJustAfterMidnightKeepsTheOriginalRhythm() {
        val p1 = schedule(3, "2027-01-12")
        val actionDay = epochDayAt(utc("2027-01-12T15:00:30Z"), seoul)
        assertEquals(day("2027-01-13"), actionDay)
        assertEquals(true, p1.isInTodayList(actionDay))
        val skipped = p1.copy(nextDueEpochDay = p1.nextDueAfterSkip(actionDay))
        assertEquals(day("2027-01-15"), skipped.nextDueEpochDay)
        assertEquals(false, skipped.isInTodayList(actionDay))
    }

    @Test
    fun tz04SkippedInSeoulStaysClosedAfterReturningToLosAngeles() {
        val p1 = schedule(3, "2027-01-12")
        val actionDay = epochDayAt(utc("2027-01-12T04:05:00Z"), seoul)
        assertEquals(day("2027-01-12"), actionDay)
        val skipped = p1.copy(nextDueEpochDay = p1.nextDueAfterSkip(actionDay))
        assertEquals(day("2027-01-15"), skipped.nextDueEpochDay)
        assertEquals(DueStatus.UPCOMING, skipped.dueStatus(today("2027-01-12T04:05:00Z", losAngeles)))
    }

    @Test
    fun skippingLongOverdueAdvancesToTheFirstRhythmDateAfterTheActionDay() {
        val p1 = schedule(3, "2027-01-01")
        assertEquals(day("2027-01-13"), p1.nextDueAfterSkip(day("2027-01-10")))
        assertEquals(day("2027-01-13"), p1.nextDueAfterSkip(day("2027-01-12")))
        assertEquals(day("2027-01-16"), p1.nextDueAfterSkip(day("2027-01-13")))
        assertEquals(day("2027-01-04"), p1.nextDueAfterSkip(day("2026-12-30")))
    }

    @Test
    fun ds01SpringForwardDayOf23Hours() {
        val p1 = schedule(1, "2027-03-14")
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(today("2027-03-14T05:00:00Z", newYork)))
        val actionDay = epochDayAt(utc("2027-03-14T07:30:00Z"), newYork)
        assertEquals(day("2027-03-14"), actionDay)
        val closed = p1.copy(nextDueEpochDay = p1.nextDueAfterCompletion(actionDay))
        assertEquals(day("2027-03-15"), closed.nextDueEpochDay)
        val step3Today = today("2027-03-15T04:30:00Z", newYork)
        assertEquals(day("2027-03-15"), step3Today)
        assertEquals(DueStatus.DUE_TODAY, closed.dueStatus(step3Today))
    }

    @Test
    fun ds02FallBackDayOf25HoursWithRepeatedHour() {
        val p1 = schedule(3, "2027-11-07")
        for (completedAt in listOf("2027-11-07T05:30:00Z", "2027-11-07T06:30:00Z")) {
            val actionDay = epochDayAt(utc(completedAt), newYork)
            assertEquals(day("2027-11-07"), actionDay, completedAt)
            assertEquals(day("2027-11-10"), p1.nextDueAfterCompletion(actionDay), completedAt)
        }
        val runCToday = today("2027-11-08T04:30:00Z", newYork)
        assertEquals(day("2027-11-07"), runCToday)
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(runCToday))
    }

    @Test
    fun ds03DayWithoutMidnightStartsAtTheTransition() {
        val p1 = schedule(3, "2027-09-05")
        val step1Today = today("2027-09-05T03:59:59Z", santiago)
        assertEquals(day("2027-09-04"), step1Today)
        assertEquals(DueStatus.UPCOMING, p1.dueStatus(step1Today))
        val step2Today = today("2027-09-05T04:00:00Z", santiago)
        assertEquals(day("2027-09-05"), step2Today)
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(step2Today))
        val actionDay = epochDayAt(utc("2027-09-05T04:00:30Z"), santiago)
        assertEquals(day("2027-09-08"), p1.nextDueAfterCompletion(actionDay))
    }

    @Test
    fun ds04RepeatedHourBeforeMidnightStaysOnTheLocalDay() {
        val p1 = schedule(3, "2027-04-03")
        val actionDay = epochDayAt(utc("2027-04-04T03:30:00Z"), santiago)
        assertEquals(day("2027-04-03"), actionDay)
        assertEquals(DueStatus.DUE_TODAY, p1.dueStatus(actionDay))
        assertEquals(day("2027-04-06"), p1.nextDueAfterCompletion(actionDay))
    }
}
