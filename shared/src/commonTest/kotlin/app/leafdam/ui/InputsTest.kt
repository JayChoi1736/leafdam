package app.leafdam.ui

import app.leafdam.RecentPlaces
import app.leafdam.data.Plant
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
    fun theThreeLatestPlacesAreOfferedOnceEach() {
        val plants = listOf("현관", "거실", null, "베란다", "거실", "침실", "주방", null, "서재", "욕실")
            .mapIndexed { index, place -> Plant(index + 1L, "식물 ${index + 1}", place) }
        assertEquals(listOf("욕실", "서재", "주방"), knownPlaces(plants, emptyList()))
        assertEquals(listOf("거실", "현관"), knownPlaces(plants.take(3), emptyList()))
        // Plants 5 and 2 stand in the same place; 3 has none and 99 is gone.
        assertEquals(listOf("거실", "현관", "욕실"), knownPlaces(plants, listOf(5, 2, 3, 99, 1)))
    }

    @Test
    fun theNewPlaceOfAnOldPlantIsOfferedFirstAndItsLastPlaceNoLonger() {
        val recent = RecentPlaces(emptyList()) {}
        val added = listOf("거실", "침실", "베란다", "서재").mapIndexed { index, place -> Plant(index + 1L, "식물 ${index + 1}", place) }
        added.forEach { recent.chosenFor(it.id) }
        assertEquals(listOf("서재", "베란다", "침실"), knownPlaces(added, recent.plantIds))

        val moved = added.map { if (it.id == 1L) it.copy(location = "욕실") else it }
        recent.chosenFor(1)
        assertEquals(listOf("욕실", "서재", "베란다"), knownPlaces(moved, recent.plantIds))
    }

    @Test
    fun recentPlantsAreStoredOnceEachWithTheLatestFirst() {
        val stored = mutableListOf<List<Long>>()
        val recent = RecentPlaces(listOf(2, 1)) { stored += it }
        recent.chosenFor(3)
        recent.chosenFor(1)
        assertEquals(listOf(1L, 3L, 2L), recent.plantIds)
        assertEquals(listOf(listOf(3L, 2L, 1L), listOf(1L, 3L, 2L)), stored)
    }

    @Test
    fun noPlaceIsOfferedBeforeOneWasGiven() {
        assertEquals(emptyList(), knownPlaces(emptyList(), listOf(1)))
        assertEquals(emptyList(), knownPlaces(listOf(Plant(1, "몬스테라")), listOf(1)))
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
