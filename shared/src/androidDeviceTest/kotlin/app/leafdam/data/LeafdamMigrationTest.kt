package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/*
 * Starts from the file an installed V1 or V2 app left behind: the createSql and setupQueries of
 * shared/schemas/app.leafdam.data.LeafdamDatabase/{1,2}.json, written with the same bundled
 * driver. Opening it with the production builder runs the migrations up to the current version,
 * and Room then checks the migrated tables against the current entities, so a migration that
 * drifts from the latest schema json fails here too.
 */
class LeafdamMigrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("leafdam-migration-test.db")

    private fun <T> withRawConnection(block: (SQLiteConnection) -> T): T {
        val connection = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            return block(connection)
        } finally {
            connection.close()
        }
    }

    private fun readPlantsRaw(): List<Plant> = withRawConnection { connection ->
        connection.prepare("SELECT id, name FROM plants ORDER BY id").use { statement ->
            buildList { while (statement.step()) add(Plant(statement.getLong(0), statement.getText(1))) }
        }
    }

    private fun userVersion(): Long = withRawConnection { connection ->
        connection.prepare("PRAGMA user_version").use { it.step(); it.getLong(0) }
    }

    private fun seedV1(): List<Plant> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)",
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '90177a6fb6d748f751174ff5dc2e4036')",
            )
            for (name in listOf("몬스테라", "삭제될 식물", "스투키 🌵\n(거실)", "고무나무")) {
                connection.prepare("INSERT INTO plants (name) VALUES (?)").use { it.bindText(1, name); it.step() }
            }
            // A gap in the ids, so the test notices renumbering.
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            connection.execSQL("PRAGMA user_version = 1")
        }
        return readPlantsRaw()
    }

    private fun readEventsRaw(): List<WateringEvent> = withRawConnection { connection ->
        connection.prepare("SELECT id, plant_id, completed_at_epoch_ms FROM watering_events ORDER BY id").use { statement ->
            buildList {
                while (statement.step()) add(WateringEvent(statement.getText(0), statement.getLong(1), statement.getLong(2)))
            }
        }
    }

    /** A V2 file: plants with an id gap, and watering history on two of them. Returns plants and events. */
    private fun seedV2(): Pair<List<Plant>, List<WateringEvent>> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`completed_at_epoch_ms` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'cfb662b99bac6226d6cb5b13c5a9878b')",
            )
            for (name in listOf("몬스테라", "삭제될 식물", "스투키 🌵\n(거실)", "고무나무")) {
                connection.prepare("INSERT INTO plants (name) VALUES (?)").use { it.bindText(1, name); it.step() }
            }
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            val history = listOf(
                Triple("e1", 1L, 1_797_300_000_000),
                Triple("e2", 1L, 1_797_400_000_000),
                Triple("e3", 3L, 1_797_350_000_000),
            )
            for ((id, plantId, at) in history) {
                connection.prepare("INSERT INTO watering_events (id, plant_id, completed_at_epoch_ms) VALUES (?, ?, ?)").use {
                    it.bindText(1, id); it.bindLong(2, plantId); it.bindLong(3, at); it.step()
                }
            }
            connection.execSQL("PRAGMA user_version = 2")
        }
        return readPlantsRaw() to readEventsRaw()
    }

    private fun openLatest(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun v1PlantsKeepIdAndNameAfterMigratingToLatest() = runBlocking {
        val saved = seedV1()
        assertEquals(listOf(1L, 3L, 4L), saved.map { it.id })

        val latest = openLatest()
        assertEquals(saved, PlantRepository(latest).getAll())
        saved.forEach {
            assertEquals(emptyList(), WateringRepository(latest).historyFor(it.id))
            assertNull(WateringScheduleRepository(latest).scheduleFor(it.id))
        }
        latest.close()

        assertEquals(3L, userVersion())
    }

    @Test
    fun migratedPlantsAcceptWateringHistoryThatSurvivesReopening() = runBlocking {
        val monstera = seedV1().first()
        val event = WateringEvent("e1", monstera.id, 1_797_400_000_000)

        val latest = openLatest()
        WateringRepository(latest).record(event)
        latest.close()

        val reopened = openLatest()
        assertEquals(listOf(event), WateringRepository(reopened).historyFor(monstera.id))
        reopened.close()
    }

    @Test
    fun v2PlantsAndWateringHistoryAreKeptAfterMigratingToV3() = runBlocking {
        val (plants, events) = seedV2()
        assertEquals(listOf(1L, 3L, 4L), plants.map { it.id })
        assertEquals(3, events.size)

        val v3 = openLatest()
        assertEquals(plants, PlantRepository(v3).getAll())
        plants.forEach { plant ->
            assertEquals(
                events.filter { it.plantId == plant.id }.sortedBy { it.completedAtEpochMillis },
                WateringRepository(v3).historyFor(plant.id),
            )
            assertNull(WateringScheduleRepository(v3).scheduleFor(plant.id))
        }
        v3.close()

        assertEquals(3L, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readEventsRaw())
    }

    @Test
    fun migratedV2PlantsAcceptScheduleThatSurvivesChangingAndReopening() = runBlocking {
        val (plants, events) = seedV2()
        val monstera = plants.first()

        val first = openLatest()
        WateringScheduleRepository(first).save(WateringSchedule(monstera.id, 7, 20_805))
        first.close()

        val second = openLatest()
        assertEquals(WateringSchedule(monstera.id, 7, 20_805), WateringScheduleRepository(second).scheduleFor(monstera.id))
        WateringScheduleRepository(second).save(WateringSchedule(monstera.id, 10, 20_808))
        second.close()

        val third = openLatest()
        assertEquals(WateringSchedule(monstera.id, 10, 20_808), WateringScheduleRepository(third).scheduleFor(monstera.id))
        assertEquals(plants, PlantRepository(third).getAll())
        assertEquals(events.filter { it.plantId == monstera.id }, WateringRepository(third).historyFor(monstera.id))
        third.close()
    }

    @Test
    fun missingV2ToV3MigrationFailsWithoutTouchingV2Records() = runBlocking {
        val (plants, events) = seedV2()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readEventsRaw())
        assertEquals(2L, userVersion())
    }

    @Test
    fun missingMigrationFailsWithoutWipingV1Plants() = runBlocking {
        val saved = seedV1()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(saved, readPlantsRaw())
        assertEquals(1L, userVersion())
    }
}
