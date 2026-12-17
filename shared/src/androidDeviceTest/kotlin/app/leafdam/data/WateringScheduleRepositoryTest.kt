package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.SQLiteException
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WateringScheduleRepositoryTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("watering-schedule-repository-test.db")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun scheduleIsReadBackPerPlant() = runBlocking {
        val db = open()
        val monstera = PlantRepository(db).add("몬스테라")
        val stucky = PlantRepository(db).add("스투키")
        val unscheduled = PlantRepository(db).add("고무나무")
        val schedules = WateringScheduleRepository(db)

        val monsteraPlan = WateringSchedule(monstera.id, intervalDays = 7, nextDueEpochDay = 20_805)
        val stuckyPlan = WateringSchedule(stucky.id, intervalDays = 30, nextDueEpochDay = 20_830)
        schedules.save(monsteraPlan)
        schedules.save(stuckyPlan)

        assertEquals(monsteraPlan, schedules.scheduleFor(monstera.id))
        assertEquals(stuckyPlan, schedules.scheduleFor(stucky.id))
        assertNull(schedules.scheduleFor(unscheduled.id))
        assertNull(schedules.scheduleFor(404))
        db.close()
    }

    @Test
    fun savingAgainChangesTheScheduleAndKeepsOnePerPlant() = runBlocking {
        val db = open()
        val monstera = PlantRepository(db).add("몬스테라")
        val stucky = PlantRepository(db).add("스투키")
        val schedules = WateringScheduleRepository(db)
        val stuckyPlan = WateringSchedule(stucky.id, 30, 20_830)
        schedules.save(WateringSchedule(monstera.id, 7, 20_805))
        schedules.save(stuckyPlan)

        val changed = WateringSchedule(monstera.id, intervalDays = 10, nextDueEpochDay = 20_808)
        schedules.save(changed)

        assertEquals(changed, schedules.scheduleFor(monstera.id))
        assertEquals(stuckyPlan, schedules.scheduleFor(stucky.id))
        db.close()
    }

    @Test
    fun savedAndChangedScheduleSurvivesClosingAndReopeningTheDatabase() = runBlocking {
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        WateringScheduleRepository(first).save(WateringSchedule(plant.id, 7, 20_805))
        first.close()

        val second = open()
        assertEquals(WateringSchedule(plant.id, 7, 20_805), WateringScheduleRepository(second).scheduleFor(plant.id))
        val changed = WateringSchedule(plant.id, 3, 20_801)
        WateringScheduleRepository(second).save(changed)
        second.close()

        val third = open()
        assertEquals(changed, WateringScheduleRepository(third).scheduleFor(plant.id))
        assertEquals(listOf(plant), PlantRepository(third).getAll())
        third.close()
    }

    @Test
    fun scheduleForUnknownPlantIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val schedules = WateringScheduleRepository(db)

        assertFailsWith<SQLiteException> { schedules.save(WateringSchedule(plantId = 404, 7, 20_805)) }

        assertNull(schedules.scheduleFor(404))
        db.close()
    }

    @Test
    fun intervalBelowOneDayIsRejectedAndTheOldScheduleStays() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val schedules = WateringScheduleRepository(db)
        val saved = WateringSchedule(plant.id, 7, 20_805)
        schedules.save(saved)

        assertFailsWith<IllegalArgumentException> { schedules.save(saved.copy(intervalDays = 0)) }
        assertFailsWith<IllegalArgumentException> { schedules.save(saved.copy(intervalDays = -1)) }

        assertEquals(saved, schedules.scheduleFor(plant.id))
        db.close()
    }
}
