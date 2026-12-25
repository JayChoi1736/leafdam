package app.leafdam.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.datetime.LocalDate

class PlantTextTest {
    private val today = LocalDate(2027, 1, 12).toEpochDays()

    private val watering = PlannedCare(RecordKind.WATERING, 7, today + 3)
    private val fertilizing = PlannedCare(RecordKind.FERTILIZING, 30, today - 2)
    private val repotting = PlannedCare(RecordKind.REPOTTING, 365, today + 100)

    @Test
    fun theEarliestCareComesNext() {
        assertEquals(fertilizing, nextCare(listOf(watering, fertilizing, repotting)))
        val tomorrow = repotting.copy(nextDueEpochDay = today + 1)
        assertEquals(tomorrow, nextCare(listOf(watering, tomorrow)))
        assertNull(nextCare(emptyList()))
    }

    @Test
    fun onOneDayWateringGoesBeforeFertilizingAndThatBeforeRepotting() {
        val (water, feed, repot) = listOf(watering, fertilizing, repotting).map { it.copy(nextDueEpochDay = today) }
        assertEquals(water, nextCare(listOf(repot, feed, water)))
        assertEquals(feed, nextCare(listOf(repot, feed)))
        assertEquals(water, nextCare(listOf(repot, water)))
    }

    /** Due today, tomorrow, the day after and yesterday. */
    private fun headlines(care: PlannedCare) = listOf(0, 1, 2, -1).map { nextCareHeadline(care.copy(nextDueEpochDay = today + it), today) }

    @Test
    fun theHeadlineSaysWhenEachCareIsDue() {
        assertEquals(
            listOf("오늘 물 줄 날이에요", "내일 물 주면 돼요", "2일 뒤에 물 주면 돼요", "물 줄 날이 1일 지났어요"),
            headlines(watering),
        )
        assertEquals(
            listOf("오늘 비료 줄 날이에요", "내일 비료 주면 돼요", "2일 뒤에 비료 주면 돼요", "비료 줄 날이 1일 지났어요"),
            headlines(fertilizing),
        )
        assertEquals(
            listOf("오늘 분갈이할 날이에요", "내일 분갈이하면 돼요", "2일 뒤에 분갈이하면 돼요", "분갈이할 날이 1일 지났어요"),
            headlines(repotting),
        )
    }

    @Test
    fun aLongNameIsCutWhereTheRestOfTheLineMattersMore() {
        assertEquals("열네 글자로 된 식물이름", shortName("열네 글자로 된 식물이름"))
        assertEquals("거실 창가에 둔 아주 큰…", shortName("거실 창가에 둔 아주 큰 떡갈고무나무"))
        assertEquals("“Monstera”", quoted("Monstera"))
    }

    @Test
    fun aPlantsCardNamesTheNextWateringShort() {
        assertEquals(
            listOf("물주기 오늘", "물주기 내일", "물주기 3일 뒤", "물주기 2일 지남", "물주기 일정 없음"),
            listOf(today, today + 1, today + 3, today - 2, null).map { wateringBadge(it, today) },
        )
    }
}
