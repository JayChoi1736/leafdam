package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

/**
 * Fertilizing and repotting schedules and their history against the real Room file
 * (docs/care-schedules.md), by the watering rules: WD-1 the device's current zone, WD-2 the date
 * fixed at recording, WD-3 action day + interval, only the open due date can be closed.
 */
class CareRepositoryTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("care-repository-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun ms(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()

    /** 2027-01-12 08:00 in Seoul, still 2027-01-11 in Los Angeles. */
    private val morning = ms("2027-01-11T23:00:00Z")

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun oneScheduleOfEachTypePerPlantApartFromWateringThatSurvivesReopening() = runBlocking {
        val db = open()
        val care = CareRepository(db)
        val plant = PlantRepository(db).add("몬스테라")
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, day("2027-01-12")))
        care.saveSchedule(CareSchedule(plant.id, CareType.REPOTTING, 1095, day("2027-03-01")))
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 14, day("2027-01-13")))

        val expected = listOf(
            CareSchedule(plant.id, CareType.FERTILIZING, 14, day("2027-01-13")),
            CareSchedule(plant.id, CareType.REPOTTING, 1095, day("2027-03-01")),
        )
        assertEquals(expected, care.schedules(), "the second fertilizing schedule replaced the first")
        assertNull(WateringScheduleRepository(db).scheduleFor(plant.id), "watering has no schedule")
        // The server's limits: 1..365 days for fertilizing, 1..1095 for repotting.
        for ((type, days) in listOf(CareType.FERTILIZING to 0, CareType.FERTILIZING to 366, CareType.REPOTTING to 1096)) {
            assertFailsWith<IllegalArgumentException>("$type $days") { care.saveSchedule(CareSchedule(plant.id, type, days, day("2027-01-12"))) }
        }
        assertFailsWith<IllegalStateException> { care.saveSchedule(CareSchedule(999, CareType.FERTILIZING, 7, day("2027-01-12"))) }
        assertEquals(expected, care.schedules(), "refused saves changed nothing")
        db.close()

        assertEquals(expected, CareRepository(open().also { it.close() }.let { open() }).schedules())
    }

    @Test
    fun completingMovesTheScheduleFromTheActionDayAndIsSafeToRepeat() = runBlocking {
        val db = open()
        val care = CareRepository(db)
        val plants = PlantRepository(db)
        val monstera = plants.add("몬스테라")
        val stucky = plants.add("스투키")
        care.saveSchedule(CareSchedule(monstera.id, CareType.FERTILIZING, 30, day("2027-01-12")))
        care.saveSchedule(CareSchedule(stucky.id, CareType.REPOTTING, 365, day("2027-01-10")))

        // WD-1: in Los Angeles it is still the 11th, so the fertilizing is not due there.
        assertEquals(CareCloseResult.NotDueYet, care.complete(monstera.id, CareType.FERTILIZING, day("2027-01-12"), "c-0", morning, losAngeles))
        assertEquals(CareCloseResult.NoSchedule, care.complete(monstera.id, CareType.REPOTTING, day("2027-01-12"), "c-0", morning, seoul))
        assertEquals(emptyList(), care.historyFor(monstera.id))

        val closed = assertIs<CareCloseResult.Closed>(care.complete(monstera.id, CareType.FERTILIZING, day("2027-01-12"), "c-1", morning, seoul))
        val expected = CareCompletion(
            "c-1", monstera.id, CareType.FERTILIZING, morning, RecordedDate.Fixed(day("2027-01-12"), "Asia/Seoul"),
            closedDueEpochDay = day("2027-01-12"), dueAfterEpochDay = day("2027-02-11"),
        )
        assertEquals(CareCloseResult.Closed(expected, day("2027-02-11")), closed)
        assertEquals(day("2027-02-11"), care.scheduleFor(monstera.id, CareType.FERTILIZING)?.nextDueEpochDay)

        // A double tap (new id, same due date) and a retry (same id) add nothing.
        assertEquals(CareCloseResult.AlreadyClosed, care.complete(monstera.id, CareType.FERTILIZING, day("2027-01-12"), "c-2", morning + 1, seoul))
        assertEquals(closed, care.complete(monstera.id, CareType.FERTILIZING, day("2027-01-12"), "c-1", morning + 2, seoul))
        assertEquals(listOf(expected), care.historyFor(monstera.id))

        // Overdue repotting: the next one counts from the day it was done (WD-3), not from the missed date.
        val repotted = assertIs<CareCloseResult.Closed>(care.complete(stucky.id, CareType.REPOTTING, day("2027-01-10"), "c-3", morning, seoul))
        assertEquals(day("2028-01-12"), repotted.nextDueEpochDay)
        assertEquals(day("2027-01-10"), repotted.completion.closedDueEpochDay)
        assertEquals(emptyList(), WateringRepository(db).historyFor(monstera.id), "care is not watering history")
        db.close()
    }

    @Test
    fun cancelingTheLatestReopensTheDueDateItClosedAndKeepsTheRowInHistory() = runBlocking {
        val db = open()
        val care = CareRepository(db)
        val plant = PlantRepository(db).add("몬스테라")
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, day("2027-01-12")))
        care.complete(plant.id, CareType.FERTILIZING, day("2027-01-12"), "c-1", morning, seoul)
        assertEquals("c-1", care.cancelable(plant.id, CareType.FERTILIZING)?.id)
        assertNull(care.cancelable(plant.id, CareType.REPOTTING))

        assertEquals(EditResult.Done(day("2027-01-12")), care.cancel("c-1", morning + 60_000))
        assertEquals(day("2027-01-12"), care.scheduleFor(plant.id, CareType.FERTILIZING)?.nextDueEpochDay, "the same due date is open again")
        assertEquals(morning + 60_000, care.historyFor(plant.id).single().canceledAtEpochMillis)
        assertEquals(EditResult.Unchanged, care.cancel("c-1", morning + 120_000))
        assertNull(care.cancelable(plant.id, CareType.FERTILIZING))

        // Only the latest, and only while the schedule still has the date it set.
        care.complete(plant.id, CareType.FERTILIZING, day("2027-01-12"), "c-2", morning + 180_000, seoul)
        care.complete(plant.id, CareType.FERTILIZING, day("2027-02-11"), "c-3", ms("2027-02-11T01:00:00Z"), seoul)
        assertEquals(EditResult.Refused(EditRefusal.NOT_LATEST), care.cancel("c-2", morning))
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, day("2027-03-20")))
        assertEquals(EditResult.Refused(EditRefusal.SCHEDULE_CHANGED), care.cancel("c-3", morning))
        assertNull(care.cancelable(plant.id, CareType.FERTILIZING))
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), care.cancel("c-missing", morning))
        assertEquals(listOf("c-1", "c-2", "c-3"), care.historyFor(plant.id).map { it.id })
        db.close()
    }

    @Test
    fun eachAccountSeesOnlyItsOwnCareAndItsChangesGoIntoItsQueue() = runBlocking {
        val db = open()
        val care = CareRepository(db)
        val partitions = AccountPartitions(db)
        val queue = ChangeQueue(db, FakeSyncServer(session = null), MemoryPhotoFiles()) { morning }
        partitions.signedIn("user-a")
        val mine = PlantRepository(db).add("몬스테라")
        care.saveSchedule(CareSchedule(mine.id, CareType.FERTILIZING, 30, day("2027-01-12")))
        care.complete(mine.id, CareType.FERTILIZING, day("2027-01-12"), "c-1", morning, seoul)
        assertEquals(3, queue.count("user-a"), "the plant, its fertilizing schedule and the completion")

        // A guest sees none of it and cannot write it.
        partitions.show(Partition.Guest)
        assertEquals(emptyList(), care.schedules())
        assertEquals(emptyList(), care.historyFor(mine.id))
        assertNull(care.cancelable(mine.id, CareType.FERTILIZING))
        assertFailsWith<IllegalStateException> { care.saveSchedule(CareSchedule(mine.id, CareType.REPOTTING, 365, day("2027-01-12"))) }
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), care.cancel("c-1", morning))

        // Guest care is queued for no one until an account takes it over (AB-1).
        val guest = PlantRepository(db).add("스투키")
        care.saveSchedule(CareSchedule(guest.id, CareType.REPOTTING, 365, day("2027-06-01")))
        assertEquals(3, queue.count("user-a"))
        partitions.signedIn("user-b")
        assertEquals(2, queue.count("user-b"), "the adopted plant and its repotting schedule")
        assertEquals(listOf(CareSchedule(guest.id, CareType.REPOTTING, 365, day("2027-06-01"))), care.schedules())

        // The server deleted user-a: every care row of it goes too.
        assertTrue(partitions.removeAccount("user-a") { true })
        partitions.signedIn("user-a")
        assertEquals(emptyList(), care.schedules())
        assertEquals(0, queue.count("user-a"))
        db.close()
    }

    @Test
    fun deletingAPlantTakesItsCareWithIt() = runBlocking {
        val db = open()
        val care = CareRepository(db)
        val plants = PlantRepository(db)
        val plant = plants.add("몬스테라")
        val other = plants.add("스투키")
        care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, day("2027-01-12")))
        care.saveSchedule(CareSchedule(plant.id, CareType.REPOTTING, 365, day("2027-01-12")))
        care.saveSchedule(CareSchedule(other.id, CareType.REPOTTING, 365, day("2027-01-20")))
        care.complete(plant.id, CareType.FERTILIZING, day("2027-01-12"), "c-1", morning, seoul)

        assertIs<PlantDeleteResult.Deleted>(plants.delete(plant.id))
        assertEquals(listOf(CareSchedule(other.id, CareType.REPOTTING, 365, day("2027-01-20"))), care.schedules())
        assertEquals(emptyList(), care.historyFor(plant.id))
        assertNull(db.syncDao().careCompletion("c-1"), "the row is gone, not only hidden")
        db.close()
    }
}
