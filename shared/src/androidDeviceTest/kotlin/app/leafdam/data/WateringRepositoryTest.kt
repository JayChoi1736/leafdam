package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.SQLiteException
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WateringRepositoryTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("watering-repository-test.db")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun eventsAreReadBackPerPlantOldestFirst() = runBlocking {
        val db = open()
        val monstera = PlantRepository(db).add("몬스테라")
        val stucky = PlantRepository(db).add("스투키")
        val watering = WateringRepository(db)

        val late = WateringEvent("e-late", monstera.id, COMPLETED, occurredAtEpochMillis = 1_797_400_000_000)
        val other = WateringEvent("e-other", stucky.id, COMPLETED, occurredAtEpochMillis = 1_797_350_000_000)
        val early = WateringEvent("e-early", monstera.id, COMPLETED, occurredAtEpochMillis = 1_797_300_000_000)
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
        val snoozed = WateringEvent("e1", plant.id, SNOOZED, 1_797_300_000_000)
        val skipped = WateringEvent("e2", plant.id, SKIPPED, 1_797_350_000_000)
        val completed = WateringEvent("e3", plant.id, COMPLETED, 1_797_400_000_000)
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
        val event = WateringEvent("3f2b6c1e-0d5a-4c8e-9a61-2b7d4e9f8c10", plant.id, COMPLETED, 1_797_400_000_000)

        assertTrue(watering.record(event))
        assertFalse(watering.record(event))
        assertFalse(watering.record(event.copy(occurredAtEpochMillis = 1_797_500_000_000)))
        assertFalse(watering.record(event.copy(kind = SKIPPED)))

        assertEquals(listOf(event), watering.historyFor(plant.id))
        db.close()
    }

    @Test
    fun everyKindSurvivesClosingAndReopeningTheDatabase() = runBlocking {
        val first = open()
        val plant = PlantRepository(first).add("몬스테라")
        val events = listOf(
            WateringEvent("e1", plant.id, COMPLETED, 1_797_300_000_000),
            WateringEvent("e2", plant.id, SNOOZED, 1_797_350_000_000),
            WateringEvent("e3", plant.id, SKIPPED, 1_797_400_000_000),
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

        assertFailsWith<SQLiteException> { watering.record(WateringEvent("e1", plantId = 404, SNOOZED, 1_797_400_000_000)) }

        assertEquals(emptyList(), watering.historyFor(404))
        db.close()
    }

    @Test
    fun blankEventIdIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        val watering = WateringRepository(db)

        assertFailsWith<IllegalArgumentException> { watering.record(WateringEvent("", plant.id, COMPLETED, 1)) }
        assertFailsWith<IllegalArgumentException> { watering.record(WateringEvent(" \t", plant.id, SKIPPED, 1)) }

        assertEquals(emptyList(), watering.historyFor(plant.id))
        db.close()
    }
}
