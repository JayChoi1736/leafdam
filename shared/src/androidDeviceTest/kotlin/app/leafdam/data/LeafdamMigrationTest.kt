package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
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
import kotlin.test.assertNull

/*
 * Starts from the file an installed V1, V2 or V3 app left behind: the createSql and setupQueries
 * of shared/schemas/app.leafdam.data.LeafdamDatabase/{1,2,3}.json, written with the same bundled
 * driver. Opening it with the production builder runs the migrations up to the current version,
 * and Room then checks the migrated tables against the current entities, so a migration that
 * drifts from the latest schema json fails here too.
 */
class LeafdamMigrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("leafdam-migration-test.db")

    /** A watering_events row as stored before V4, when every row was a completion. */
    private data class LegacyEvent(val id: String, val plantId: Long, val completedAtEpochMillis: Long)

    /** A watering_events row as stored from V4 on. */
    private data class StoredEvent(val id: String, val plantId: Long, val occurredAtEpochMillis: Long, val kind: String)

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

    private fun readLegacyEventsRaw(): List<LegacyEvent> = withRawConnection { connection ->
        connection.prepare("SELECT id, plant_id, completed_at_epoch_ms FROM watering_events ORDER BY id").use { statement ->
            buildList {
                while (statement.step()) add(LegacyEvent(statement.getText(0), statement.getLong(1), statement.getLong(2)))
            }
        }
    }

    private fun readStoredEventsRaw(): List<StoredEvent> = withRawConnection { connection ->
        connection.prepare("SELECT id, plant_id, occurred_at_epoch_ms, kind FROM watering_events ORDER BY id").use { statement ->
            buildList {
                while (statement.step()) {
                    add(StoredEvent(statement.getText(0), statement.getLong(1), statement.getLong(2), statement.getText(3)))
                }
            }
        }
    }

    private fun readSchedulesRaw(): List<WateringSchedule> = withRawConnection { connection ->
        connection.prepare("SELECT plant_id, interval_days, next_due_epoch_day FROM watering_schedules ORDER BY plant_id").use {
            buildList { while (it.step()) add(WateringSchedule(it.getLong(0), it.getLong(1).toInt(), it.getLong(2))) }
        }
    }

    /**
     * A V2 file (or a V3 file when [v3] is true): plants with an id gap and watering history on
     * two of them; V3 also has a schedule for the first plant.
     */
    private fun seedWithHistory(v3: Boolean): Pair<List<Plant>, List<LegacyEvent>> {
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
            if (v3) {
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                        "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                        "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
                )
            }
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            val identityHash = if (v3) "1aa1604816554bf09e324ccf1227f1d7" else "cfb662b99bac6226d6cb5b13c5a9878b"
            connection.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
            for (name in listOf("몬스테라", "삭제될 식물", "스투키 🌵\n(거실)", "고무나무")) {
                connection.prepare("INSERT INTO plants (name) VALUES (?)").use { it.bindText(1, name); it.step() }
            }
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            val history = listOf(
                LegacyEvent("e1", 1L, 1_797_300_000_000),
                LegacyEvent("e2", 1L, 1_797_400_000_000),
                LegacyEvent("e3", 3L, 1_797_350_000_000),
            )
            for (event in history) {
                connection.prepare("INSERT INTO watering_events (id, plant_id, completed_at_epoch_ms) VALUES (?, ?, ?)").use {
                    it.bindText(1, event.id); it.bindLong(2, event.plantId); it.bindLong(3, event.completedAtEpochMillis); it.step()
                }
            }
            if (v3) connection.execSQL("INSERT INTO watering_schedules VALUES (1, 7, 20805)")
            connection.execSQL("PRAGMA user_version = ${if (v3) 3 else 2}")
        }
        return readPlantsRaw() to readLegacyEventsRaw()
    }

    private fun LegacyEvent.asCompleted() = WateringEvent(id, plantId, COMPLETED, completedAtEpochMillis)

    private fun LegacyEvent.asStoredCompleted() = StoredEvent(id, plantId, completedAtEpochMillis, "completed")

    private fun openLatest(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    /** Every old row comes back through the repository unchanged and as a completion. */
    private suspend fun assertHistoryKeptAsCompleted(db: LeafdamDatabase, plants: List<Plant>, legacy: List<LegacyEvent>) {
        plants.forEach { plant ->
            assertEquals(
                legacy.filter { it.plantId == plant.id }.sortedBy { it.completedAtEpochMillis }.map { it.asCompleted() },
                WateringRepository(db).historyFor(plant.id),
            )
        }
    }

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

        assertEquals(4L, userVersion())
    }

    @Test
    fun migratedV1PlantsAcceptEveryKindOfHistoryThatSurvivesReopening() = runBlocking {
        val monstera = seedV1().first()
        val events = listOf(
            WateringEvent("e1", monstera.id, COMPLETED, 1_797_300_000_000),
            WateringEvent("e2", monstera.id, SNOOZED, 1_797_350_000_000),
            WateringEvent("e3", monstera.id, SKIPPED, 1_797_400_000_000),
        )

        val latest = openLatest()
        events.forEach { WateringRepository(latest).record(it) }
        latest.close()

        val reopened = openLatest()
        assertEquals(events, WateringRepository(reopened).historyFor(monstera.id))
        reopened.close()
    }

    @Test
    fun v2PlantsAndWateringHistoryAreKeptAsCompletionsAfterMigratingToLatest() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = false)
        assertEquals(listOf(1L, 3L, 4L), plants.map { it.id })
        assertEquals(3, legacy.size)

        val latest = openLatest()
        assertEquals(plants, PlantRepository(latest).getAll())
        assertHistoryKeptAsCompleted(latest, plants, legacy)
        plants.forEach { assertNull(WateringScheduleRepository(latest).scheduleFor(it.id)) }
        latest.close()

        assertEquals(4L, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(legacy.map { it.asStoredCompleted() }, readStoredEventsRaw())
    }

    @Test
    fun migratedV2PlantsAcceptScheduleThatSurvivesChangingAndReopening() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = false)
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
        assertHistoryKeptAsCompleted(third, plants, legacy)
        third.close()
    }

    @Test
    fun v3RecordsAreKeptAndOldHistoryBecomesCompletionsAfterMigratingToV4() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = true)
        val schedules = readSchedulesRaw()
        assertEquals(listOf(WateringSchedule(1, 7, 20_805)), schedules)

        val v4 = openLatest()
        assertEquals(plants, PlantRepository(v4).getAll())
        assertHistoryKeptAsCompleted(v4, plants, legacy)
        assertEquals(schedules.single(), WateringScheduleRepository(v4).scheduleFor(1))
        v4.close()

        assertEquals(4L, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(legacy.map { it.asStoredCompleted() }, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
    }

    @Test
    fun snoozesAndSkipsAddedAfterV3MigrationStayApartFromOldCompletionsAcrossReopening() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = true)
        val monstera = plants.first()
        val snoozed = WateringEvent("e4", monstera.id, SNOOZED, 1_797_350_000_000)
        val skipped = WateringEvent("e5", monstera.id, SKIPPED, 1_797_500_000_000)

        val first = openLatest()
        listOf(snoozed, skipped).forEach { WateringRepository(first).record(it) }
        first.close()

        val reopened = openLatest()
        val (e1, e2) = legacy.filter { it.plantId == monstera.id }.map { it.asCompleted() }
        assertEquals(listOf(e1, snoozed, e2, skipped), WateringRepository(reopened).historyFor(monstera.id))
        reopened.close()
    }

    @Test
    fun missingV3ToV4MigrationFailsWithoutTouchingV3Records() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = true)
        val schedules = readSchedulesRaw()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(legacy, readLegacyEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(3L, userVersion())
    }

    @Test
    fun missingV2ToV3MigrationFailsWithoutTouchingV2Records() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = false)

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_3_4)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(legacy, readLegacyEventsRaw())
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

    @Test
    fun unknownStoredKindFailsLoudlyAndTheRowIsKept() = runBlocking {
        val monstera = seedV1().first()
        openLatest().apply { PlantRepository(this).getAll() }.close() // Room opens, and migrates, on first use
        withRawConnection {
            it.execSQL("INSERT INTO watering_events (id, plant_id, occurred_at_epoch_ms, kind) VALUES ('e1', ${monstera.id}, 1, 'paused')")
        }

        val db = openLatest()
        assertFailsWith<IllegalStateException> { WateringRepository(db).historyFor(monstera.id) }
        db.close()

        assertEquals(listOf(StoredEvent("e1", monstera.id, 1, "paused")), readStoredEventsRaw())
    }
}
