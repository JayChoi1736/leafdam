package app.leafdam.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class InputsTest {
    private val today = 20830L // 2027-01-12

    @Test
    fun plantNameIsRequiredAndBothFieldsAreTrimmed() {
        assertEquals(PlantInput.BlankName, parsePlantInput("", "거실"))
        assertEquals(PlantInput.BlankName, parsePlantInput(" \t ", ""))
        assertEquals(PlantInput.Valid("몬스테라", "거실 창가"), parsePlantInput("  몬스테라 ", " 거실 창가 "))
        assertEquals(PlantInput.Valid("스투키 🌵", null), parsePlantInput("스투키 🌵", "   "))
    }

    @Test
    fun intervalMustBePickedFromOneTo365() {
        listOf(null, 0, -1, 366).forEach {
            assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, null), checkSchedule(it, today, null, today), "interval $it")
        }
        assertEquals(ScheduleInputResult(ScheduleInput(1, today), null, null), checkSchedule(1, today, null, today))
        assertEquals(ScheduleInputResult(ScheduleInput(365, today), null, null), checkSchedule(365, today, null, today))
    }

    @Test
    fun nextDayMustBePickedFromTodayTo365DaysOn() {
        assertEquals(ScheduleInputResult(null, null, ERROR_NEXT_DAY), checkSchedule(3, null, null, today))
        listOf(today - 1, today + 366).forEach {
            assertEquals(ScheduleInputResult(null, null, ERROR_NEXT_DAY_RANGE), checkSchedule(3, it, null, today), "next $it")
        }
        assertEquals(ScheduleInput(3, today), checkSchedule(3, today, null, today).input)
        assertEquals(ScheduleInput(3, today + 365), checkSchedule(3, today + 365, null, today).input)
    }

    @Test
    fun theSavedDayMayStayWhenOverdueAndNoOtherPastDayMay() {
        val yesterday = today - 1
        assertEquals(ScheduleInputResult(ScheduleInput(3, yesterday), null, null), checkSchedule(3, yesterday, yesterday, today))
        assertEquals(ScheduleInputResult(null, null, ERROR_NEXT_DAY_RANGE), checkSchedule(3, yesterday, yesterday - 1, today))
        assertEquals(ScheduleInput(3, today), checkSchedule(3, today, yesterday, today).input)
    }

    @Test
    fun bothErrorsAreReportedTogether() {
        assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, ERROR_NEXT_DAY), checkSchedule(null, null, null, today))
        assertEquals(ScheduleInputResult(null, ERROR_INTERVAL, ERROR_NEXT_DAY_RANGE), checkSchedule(0, today - 2, null, today))
    }

    @Test
    fun errorsSayWhatToPick() {
        assertEquals("주기를 골라 주세요.", ERROR_INTERVAL)
        assertEquals("다음 날짜를 골라 주세요.", ERROR_NEXT_DAY)
        assertEquals("달력에서 날짜를 다시 골라 주세요.", ERROR_NEXT_DAY_RANGE)
    }
}
