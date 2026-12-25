package app.leafdam.schedule

import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.Plant
import app.leafdam.data.WateringSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

/** Today's list as the home screen builds it: todayTasks(plants, schedules, epochDayAt(now, zone)). */
class TodayTasksTest {
    private val seoul = TimeZone.of("Asia/Seoul")
    private val la = TimeZone.of("America/Los_Angeles")
    private val jan11 = LocalDate(2027, 1, 11).toEpochDays()
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()

    private val monstera = Plant(1, "몬스테라", "거실")
    private val stucky = Plant(2, "스투키")
    private val rubber = Plant(3, "고무나무")

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilliseconds()

    private fun listAt(iso: String, zone: TimeZone, plants: List<Plant>, schedules: List<WateringSchedule>) =
        todayTasks(plants, schedules, epochDayAt(ms(iso), zone)).map { it.plant.name to it.status }

    @Test
    fun noPlantsOrNoSchedulesGiveAnEmptyList() {
        assertEquals(emptyList(), todayTasks(emptyList(), emptyList(), jan12))
        assertEquals(emptyList(), todayTasks(listOf(monstera, stucky), emptyList(), jan12))
    }

    @Test
    fun seoulMidnightIsTheBoundaryNotUtcMidnight() {
        val schedules = listOf(WateringSchedule(monstera.id, 3, jan12))
        // 2027-01-11 23:59:59.999 KST: not yet.
        assertEquals(emptyList(), listAt("2027-01-11T14:59:59.999Z", seoul, listOf(monstera), schedules))
        // 2027-01-12 00:00:00.000 KST (still 01-11 in UTC): due today (MN-01, WR-2/WR-3).
        assertEquals(
            listOf("몬스테라" to DueStatus.DUE_TODAY),
            listAt("2027-01-11T15:00:00Z", seoul, listOf(monstera), schedules),
        )
    }

    @Test
    fun movingFromSeoulToLosAngelesRecomputesTodayAtTheSameInstant() {
        // TZ-01 with WD-1 (current device zone): the same instant is 01-12 in Seoul, 01-11 in LA.
        val schedules = listOf(WateringSchedule(monstera.id, 3, jan12))
        val instant = "2027-01-11T23:00:00Z"
        assertEquals(listOf("몬스테라" to DueStatus.DUE_TODAY), listAt(instant, seoul, listOf(monstera), schedules))
        assertEquals(emptyList(), listAt(instant, la, listOf(monstera), schedules))
        // LA midnight of 01-12 brings it back.
        assertEquals(listOf("몬스테라" to DueStatus.DUE_TODAY), listAt("2027-01-12T08:00:00Z", la, listOf(monstera), schedules))
        assertEquals(emptyList(), listAt("2027-01-12T07:59:59.999Z", la, listOf(monstera), schedules))
    }

    @Test
    fun overdueStaysUntilClosedAndUpcomingIsLeftOut() {
        // WD-6: an open watering past its date stays in the list, marked overdue.
        val schedules = listOf(
            WateringSchedule(monstera.id, 3, jan12),
            WateringSchedule(stucky.id, 7, jan12 - 5),
            WateringSchedule(rubber.id, 2, jan12 + 1),
        )
        assertEquals(
            listOf(stucky to DueStatus.OVERDUE, monstera to DueStatus.DUE_TODAY),
            todayTasks(listOf(monstera, stucky, rubber), schedules, jan12).map { it.plant to it.status },
        )
        // A day later the today one turns overdue, the upcoming one becomes due; still one row per plant.
        val nextDay = todayTasks(listOf(monstera, stucky, rubber), schedules, jan12 + 1)
        assertEquals(listOf(stucky.id, monstera.id, rubber.id), nextDay.map { it.plant.id })
        assertEquals(listOf(DueStatus.OVERDUE, DueStatus.OVERDUE, DueStatus.DUE_TODAY), nextDay.map { it.status })
    }

    @Test
    fun sameDueDateIsOrderedByPlantAndAScheduleWithoutAPlantIsIgnored() {
        val schedules = listOf(WateringSchedule(stucky.id, 1, jan11), WateringSchedule(monstera.id, 1, jan11), WateringSchedule(99, 1, jan11))
        assertEquals(listOf(monstera, stucky), todayTasks(listOf(monstera, stucky), schedules, jan11).map { it.plant })
    }

    @Test
    fun upcomingCareIsTheNextSevenDaysAcrossKindsSoonestFirst() {
        val waterings = listOf(
            WateringSchedule(monstera.id, 3, jan12), // due today
            WateringSchedule(stucky.id, 7, jan12 + 7),
            WateringSchedule(rubber.id, 9, jan12 + 8),
            WateringSchedule(99, 1, jan12 + 1), // no such plant here
        )
        val care = listOf(
            CareSchedule(monstera.id, CareType.REPOTTING, 365, jan12 + 7),
            CareSchedule(monstera.id, CareType.FERTILIZING, 30, jan12 + 1),
            CareSchedule(stucky.id, CareType.FERTILIZING, 30, jan12 - 1), // overdue
        )
        assertEquals(
            listOf(
                UpcomingCare(monstera, ScheduleKind.FERTILIZING, jan12 + 1),
                UpcomingCare(monstera, ScheduleKind.REPOTTING, jan12 + 7),
                UpcomingCare(stucky, ScheduleKind.WATERING, jan12 + 7),
            ),
            upcomingCare(listOf(monstera, stucky, rubber), waterings, care, jan12),
        )
    }

    @Test
    fun aFreeWeekStaysEmptyHoweverCloseTheDayAfterItIs() {
        val waterings = listOf(WateringSchedule(monstera.id, 30, jan12 + 8))
        val care = listOf(CareSchedule(monstera.id, CareType.REPOTTING, 365, jan12 + 200))
        assertEquals(emptyList(), upcomingCare(listOf(monstera), waterings, care, jan12))
        // A day later the same watering is seven days away.
        assertEquals(listOf(UpcomingCare(monstera, ScheduleKind.WATERING, jan12 + 8)), upcomingCare(listOf(monstera), waterings, care, jan12 + 1))
    }

    @Test
    fun computingTheListChangesNoSchedule() {
        val schedule = WateringSchedule(monstera.id, 3, jan12 - 10)
        val result = todayTasks(listOf(monstera), listOf(schedule), jan12)
        assertEquals(schedule, result.single().schedule) // WR-4: passing midnight closes nothing
    }
}
