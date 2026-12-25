package app.leafdam.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth

class DaysTest {

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private val today = day("2027-01-12")

    @Test
    fun aDateNamesItsYearOnlyWhenItIsNotThisYear() {
        assertEquals("1월 12일", dateText(today, today))
        assertEquals("1월 1일", dateText(day("2027-01-01"), today))
        assertEquals("12월 31일", dateText(day("2027-12-31"), today))
        assertEquals("2026년 12월 31일", dateText(day("2026-12-31"), today))
        assertEquals("2028년 1월 1일", dateText(day("2028-01-01"), today))
    }

    @Test
    fun weekdaysAreShortOnScreenAndWholeWhenSpoken() {
        assertEquals(
            listOf("1월 11일 (월)", "1월 12일 (화)", "1월 13일 (수)", "1월 14일 (목)", "1월 15일 (금)", "1월 16일 (토)", "1월 17일 (일)"),
            (-1L..5L).map { dayLabel(today + it, today) },
        )
        assertEquals("2026년 12월 31일 (목)", dayLabel(day("2026-12-31"), today))
        assertEquals("1월 12일 화요일", spokenDay(today, today))
        assertEquals("2026년 12월 31일 목요일", spokenDay(day("2026-12-31"), today))
    }

    @Test
    fun daysAreCountedFromToday() {
        assertEquals(listOf("2일 지남", "1일 지남", "오늘", "내일", "2일 뒤"), (-2L..2L).map { dueLabel(today + it, today) })
        assertEquals("10일 지남", dueLabel(today - 10, today))
        assertEquals(listOf("2일 전", "어제", "오늘", "내일", "2일 뒤"), (-2L..2L).map { pastDayLabel(today + it, today) })
    }

    @Test
    fun theNextCareIsFromTodayToTheLongestInterval() {
        val days = nextCareDays(today, 365)
        assertTrue(today in days)
        assertTrue(day("2028-01-12") in days)
        assertFalse(day("2027-01-11") in days)
        assertFalse(day("2028-01-13") in days)
    }

    @Test
    fun aGrowthRecordIsFromAnyDayUpToToday() {
        val days = growthDays(today)
        assertTrue(today in days)
        assertTrue(day("1900-01-01") in days)
        assertFalse(day("2027-01-13") in days)
    }

    @Test
    fun quickDays() {
        assertEquals(listOf(QuickDay("오늘", 20830), QuickDay("내일", 20831), QuickDay("일주일 뒤", 20837)), nextCareQuickDays(today))
        assertEquals(listOf(QuickDay("오늘", 20830), QuickDay("어제", 20829), QuickDay("일주일 전", 20823)), growthQuickDays(today))
    }

    @Test
    fun theCalendarHasEveryMonthWithADayToPick() {
        val months = CalendarMonths(nextCareDays(today, 365), shown = today)
        assertEquals(13, months.count)
        assertEquals(YearMonth(2027, 1), months[0])
        assertEquals(YearMonth(2027, 12), months[11])
        assertEquals(YearMonth(2028, 1), months[12])
        assertEquals(2027..2028, months.years)
        assertEquals(0, months.pageOf(today))
        assertEquals(2, months.pageOf(day("2027-03-31")))
        assertEquals(12, months.pageOf(day("2028-01-12")))
    }

    @Test
    fun anOverdueDayAddsItsMonthToTheCalendar() {
        val months = CalendarMonths(nextCareDays(today, 365), shown = day("2026-12-30"))
        assertEquals(14, months.count)
        assertEquals(YearMonth(2026, 12), months[0])
        assertEquals(YearMonth(2028, 1), months[13])
        assertEquals(2026..2028, months.years)
        assertEquals(0, months.pageOf(day("2026-12-30")))
        assertEquals(1, months.pageOf(today))
        // Overdue in the month of today: that month is there already.
        assertEquals(13, CalendarMonths(nextCareDays(today, 365), shown = day("2027-01-05")).count)
    }

    @Test
    fun anotherYearOpensOnTheSameMonthOrTheClosestOneItHas() {
        val months = CalendarMonths(nextCareDays(today, 365), shown = day("2026-12-30")) // 2026-12 to 2028-01
        assertEquals(YearMonth(2027, 1), months[months.pageInYear(13, 2027)])
        assertEquals(YearMonth(2027, 12), months[months.pageInYear(0, 2027)])
        assertEquals(YearMonth(2028, 1), months[months.pageInYear(6, 2028)])
        assertEquals(YearMonth(2026, 12), months[months.pageInYear(6, 2026)])
    }

    @Test
    fun aMonthStartsUnderItsWeekdayInAWeekFromSunday() {
        assertEquals(5, YearMonth(2027, 1).blanksBeforeFirstDay())
        assertEquals(0, YearMonth(2026, 2).blanksBeforeFirstDay())
    }

    @Test
    fun theSummarySaysWhatIsPickedSoFar() {
        assertEquals("주기를 골라 주세요.", intervalSummary(null, null, today))
        assertEquals("주기를 골라 주세요.", intervalSummary(null, today, today))
        assertEquals("7일마다", intervalSummary(7, null, today))
        assertEquals("7일마다 · 다음은 1월 12일 (화)", intervalSummary(7, today, today))
        assertEquals("2년(730일)마다 · 다음은 1월 12일 (화)", intervalSummary(730, today, today, inYears = true))
    }

    @Test
    fun wholeYearsAreYearsOnlyWhereTheyAreCountedSo() {
        assertEquals(listOf("180일", "1년", "400일", "2년", "3년"), listOf(180, 365, 400, 730, 1095).map { intervalName(it, inYears = true) })
        assertEquals("365일", intervalName(365, inYears = false))
    }

    @Test
    fun aCalendarSaysWhichDaysItOffers() {
        assertEquals("오늘부터 날짜를 고를 수 있어요", rangeHint(nextCareDays(today, 365), today))
        assertEquals("오늘까지 날짜를 고를 수 있어요", rangeHint(growthDays(today), today))
    }
}
