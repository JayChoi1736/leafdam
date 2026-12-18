package app.leafdam.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.LocalDate

class InputsTest {
    @Test
    fun plantNameIsRequiredAndBothFieldsAreTrimmed() {
        assertEquals(PlantInput.BlankName, parsePlantInput("", "거실"))
        assertEquals(PlantInput.BlankName, parsePlantInput(" \t ", ""))
        assertEquals(PlantInput.Valid("몬스테라", "거실 창가"), parsePlantInput("  몬스테라 ", " 거실 창가 "))
        assertEquals(PlantInput.Valid("스투키 🌵", null), parsePlantInput("스투키 🌵", "   "))
    }

    @Test
    fun intervalMustBeAWholeNumberFromOneTo365() {
        listOf("", " ", "0", "-1", "366", "abc", "1.5", "3일", "99999999999").forEach {
            val result = parseScheduleInput(it, "0", hasSchedule = false)
            assertEquals(null, result.input, "interval '$it'")
            assertEquals(ERROR_INTERVAL, result.intervalError, "interval '$it'")
            assertEquals(null, result.nextInError)
        }
        assertEquals(ScheduleInput(1, 0), parseScheduleInput("1", "0", hasSchedule = false).input)
        assertEquals(ScheduleInput(365, 365), parseScheduleInput(" 365 ", "365", hasSchedule = false).input)
    }

    @Test
    fun daysUntilNextIsRequiredForANewScheduleAndOptionalWhenEditing() {
        val missing = parseScheduleInput("3", "", hasSchedule = false)
        assertEquals(null, missing.input)
        assertEquals(ERROR_NEXT_IN, missing.nextInError)
        assertEquals(ScheduleInput(3, null), parseScheduleInput("3", " ", hasSchedule = true).input)
        listOf("-1", "366", "x").forEach {
            assertEquals(ERROR_NEXT_IN, parseScheduleInput("3", it, hasSchedule = true).nextInError, "next '$it'")
        }
    }

    @Test
    fun bothErrorsAreReportedTogether() {
        val result = parseScheduleInput("0", "-2", hasSchedule = false)
        assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, ERROR_NEXT_IN), result)
    }

    @Test
    fun datesAreShownAsCalendarDatesWithARelativeLabel() {
        val jan12 = LocalDate(2027, 1, 12).toEpochDays()
        assertEquals("2027-01-12", formatEpochDay(jan12))
        assertEquals("오늘", relativeDueLabel(jan12, jan12))
        assertEquals("내일", relativeDueLabel(jan12 + 1, jan12))
        assertEquals("3일 후", relativeDueLabel(jan12 + 3, jan12))
        assertEquals("1일 지남", relativeDueLabel(jan12 - 1, jan12))
        assertEquals("10일 지남", relativeDueLabel(jan12 - 10, jan12))
    }
}
