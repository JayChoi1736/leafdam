package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.SQLiteException
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.schedule.HistoryDay
import app.leafdam.schedule.historyDay
import app.leafdam.schedule.recordedDateAt
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.util.TimeZone as JavaTimeZone

class WateringRepositoryTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("watering-repository-test.db")
    private val originalZone: JavaTimeZone = JavaTimeZone.getDefault()
    private val seoul = TimeZone.of("Asia/Seoul")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    /** An event recorded in Seoul. */
    private fun event(id: String, plantId: Long, kind: WateringEventKind, occurredAtEpochMillis: Long) =
        WateringEvent(id, plantId, kind, occurredAtEpochMillis, recordedDateAt(occurredAtEpochMillis, seoul))

    /** Moves the device clock's zone, as the user changing the system time zone does. */
    private fun moveDeviceTo(zoneId: String) {
        JavaTimeZone.setDefault(JavaTimeZone.getTimeZone(zoneId))
        assertEquals(zoneId, TimeZone.currentSystemDefault().id)
    }

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
        JavaTimeZone.setDefault(originalZone)
    }

    @Test
    fun eventsAreReadBackPerPlantOldestFirst() = runBlocking {
        val db = open()
        val monstera = PlantRepository(db).add("몬스테라")
        val stucky = PlantRepository(db).add("스투키")
        val watering = WateringRepository(db)

        val late = event("e-late", monstera.id, COMPLETED, occurredAtEpochMillis = 1_797_400_000_000)
        val other = event("e-other", stucky.id, COMPLETED, occurredAtEpochMillis = 1_797_350_000_000)
        val early = event("e-early", monstera.id, COMPLETED, occurredAtEpochMillis = 1_797_300_000_000)
        listOf(late, other, early).forEach { assertTrue(watering.record(it)) }

        assertEquals(listOf(early, late), watering.historyFor(monstera.id))
        assertEquals(listOf(other), watering.historyFor(stucky.id))
        db.close()
    }

    @Test
    fun completedSnoozedAndSkippedAreStoredAndReadBackAsDifferentKinds() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val watering = WateringRepository(db)
        val snoozed = event("e1", plant.id, SNOOZED, 1_797_300_000_000)
        val skipped = event("e2", plant.id, SKIPPED, 1_797_350_000_000)
        val completed = event("e3", plant.id, COMPLETED, 1_797_400_000_000)
        listOf(completed, skipped, snoozed).forEach { assertTrue(watering.record(it)) }

        val history = watering.historyFor(plant.id)

        assertEquals(listOf(snoozed, skipped, completed), history)
        assertEquals(listOf(SNOOZED, SKIPPED, COMPLETED), history.map { it.kind })
        assertEquals(listOf(completed), history.filter { it.kind == COMPLETED })
        db.close()
    }

    @Test
    fun savingTheSameEventIdAgainKeepsOneRecord() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val watering = WateringRepository(db)
        val event = event("3f2b6c1e-0d5a-4c8e-9a61-2b7d4e9f8c10", plant.id, COMPLETED, 1_797_400_000_000)

        assertTrue(watering.record(event))
        assertFalse(watering.record(event))
        assertFalse(watering.record(event("3f2b6c1e-0d5a-4c8e-9a61-2b7d4e9f8c10", plant.id, COMPLETED, 1_797_500_000_000)))
        assertFalse(watering.record(event.copy(kind = SKIPPED)))

        assertEquals(listOf(event), watering.historyFor(plant.id))
        db.close()
    }

    @Test
    fun everyKindSurvivesClosingAndReopeningTheDatabase() = runBlocking {
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        val events = listOf(
            event("e1", plant.id, COMPLETED, 1_797_300_000_000),
            event("e2", plant.id, SNOOZED, 1_797_350_000_000),
            event("e3", plant.id, SKIPPED, 1_797_400_000_000),
        )
        events.forEach { WateringRepository(first).record(it) }
        first.close()

        val reopened = open()
        assertEquals(events, WateringRepository(reopened).historyFor(plant.id))
        assertEquals(listOf(plant), PlantRepository(reopened).getAll())
        reopened.close()
    }

    @Test
    fun eventForUnknownPlantIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)

        assertFailsWith<SQLiteException> { watering.record(event("e1", plantId = 404, SNOOZED, 1_797_400_000_000)) }

        assertEquals(emptyList(), watering.historyFor(404))
        db.close()
    }

    @Test
    fun blankEventIdIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val watering = WateringRepository(db)

        assertFailsWith<IllegalArgumentException> { watering.record(event("", plant.id, COMPLETED, 1)) }
        assertFailsWith<IllegalArgumentException> { watering.record(event(" \t", plant.id, SKIPPED, 1)) }

        assertEquals(emptyList(), watering.historyFor(plant.id))
        db.close()
    }

    @Test
    fun newEventWithoutAFixedOrWithAWrongRecordedDateIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val watering = WateringRepository(db)
        val at = 1_797_400_000_000L // 2026-12-16 14:46:40 KST

        assertFailsWith<IllegalArgumentException> {
            watering.record(WateringEvent("e1", plant.id, COMPLETED, at, RecordedDate.Legacy))
        }
        assertFailsWith<IllegalArgumentException> {
            watering.record(WateringEvent("e2", plant.id, SNOOZED, at, RecordedDate.Fixed(day("2026-12-15"), "Asia/Seoul")))
        }
        assertFailsWith<IllegalArgumentException> {
            watering.record(WateringEvent("e3", plant.id, SKIPPED, at, RecordedDate.Fixed(day("2026-12-16"), "Not/AZone")))
        }
        assertEquals(emptyList(), watering.historyFor(plant.id))

        val valid = WateringEvent("e4", plant.id, SKIPPED, at, RecordedDate.Fixed(day("2026-12-16"), "Asia/Seoul"))
        assertTrue(watering.record(valid))
        assertEquals(listOf(valid), watering.historyFor(plant.id))
        db.close()
    }

    /**
     * TZ-03 for all three kinds: recorded on 2027-01-12 08:00 KST in Seoul, the device then moves
     * to Los Angeles (2027-01-11 15:00 PST) and the app restarts.
     */
    @Test
    fun seoulRecordsKeepTheirSeoulDateAfterTheDeviceMovesToLosAngelesAndTheAppRestarts() = runBlocking {
        moveDeviceTo("Asia/Seoul")
        val at = 1_799_708_400_000L // 2027-01-11T23:00:00Z
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        val recorded = WateringEventKind.entries.mapIndexed { i, kind ->
            WateringEvent("e$i", plant.id, kind, at + i, recordedDateAt(at + i, TimeZone.currentSystemDefault()))
        }
        recorded.forEach { assertTrue(WateringRepository(first).record(it)) }
        first.close()

        moveDeviceTo("America/Los_Angeles")
        val reopened = open()
        val history = WateringRepository(reopened).historyFor(plant.id)
        reopened.close()

        assertEquals(recorded, history)
        assertEquals(listOf(COMPLETED, SNOOZED, SKIPPED), history.map { it.kind })
        history.forEach {
            assertEquals(RecordedDate.Fixed(day("2027-01-12"), "Asia/Seoul"), it.recordedDate)
            assertEquals(HistoryDay(day("2027-01-12"), isFixed = true), it.historyDay(TimeZone.currentSystemDefault()))
        }
    }

    /** The reverse trip: recorded on 2027-01-11 23:00 PST, read after moving to Seoul (01-12 16:00 KST). */
    @Test
    fun losAngelesRecordsKeepTheirLosAngelesDateAfterTheDeviceMovesToSeoulAndTheAppRestarts() = runBlocking {
        moveDeviceTo("America/Los_Angeles")
        val at = 1_799_737_200_000L // 2027-01-12T07:00:00Z
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        val recorded = WateringEventKind.entries.mapIndexed { i, kind ->
            WateringEvent("e$i", plant.id, kind, at + i, recordedDateAt(at + i, TimeZone.currentSystemDefault()))
        }
        recorded.forEach { assertTrue(WateringRepository(first).record(it)) }
        first.close()

        moveDeviceTo("Asia/Seoul")
        val reopened = open()
        val history = WateringRepository(reopened).historyFor(plant.id)
        reopened.close()

        assertEquals(recorded, history)
        history.forEach {
            assertEquals(RecordedDate.Fixed(day("2027-01-11"), "America/Los_Angeles"), it.recordedDate)
            assertEquals(HistoryDay(day("2027-01-11"), isFixed = true), it.historyDay(TimeZone.currentSystemDefault()))
        }
    }

    /** DS-02: two records at 01:30 on the fall-back night in New York, an hour apart, both on 11-07. */
    @Test
    fun fallBackNightRecordsKeepBothInstantsAndTheSameDateAcrossRestart() = runBlocking {
        moveDeviceTo("America/New_York")
        val edt = 1_825_565_400_000L // 2027-11-07T05:30:00Z, 01:30 EDT
        val est = edt + 3_600_000 // 2027-11-07T06:30:00Z, 01:30 EST
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        val recorded = listOf(
            WateringEvent("a", plant.id, COMPLETED, edt, recordedDateAt(edt, TimeZone.currentSystemDefault())),
            WateringEvent("b", plant.id, SKIPPED, est, recordedDateAt(est, TimeZone.currentSystemDefault())),
        )
        recorded.forEach { assertTrue(WateringRepository(first).record(it)) }
        first.close()

        moveDeviceTo("Asia/Seoul")
        val reopened = open()
        val history = WateringRepository(reopened).historyFor(plant.id)
        reopened.close()

        assertEquals(recorded, history)
        assertEquals(listOf(edt, est), history.map { it.occurredAtEpochMillis })
        history.forEach { assertEquals(RecordedDate.Fixed(day("2027-11-07"), "America/New_York"), it.recordedDate) }
    }
}
