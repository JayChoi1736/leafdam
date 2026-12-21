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
import app.leafdam.schedule.historyDay
import app.leafdam.schedule.recordedDateAt
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The schema version every migration path ends at (LeafdamDatabase.version). */
private const val LATEST_VERSION = 13L

/*
 * Starts from the file an installed V1, V2, V3 or V4 app left behind: the createSql and setupQueries
 * of shared/schemas/app.leafdam.data.LeafdamDatabase/{1,2,3,4}.json, written with the same bundled
 * driver. Opening it with the production builder runs the migrations up to the current version,
 * and Room then checks the migrated tables against the current entities, so a migration that
 * drifts from the latest schema json fails here too.
 */
class LeafdamMigrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("leafdam-migration-test.db")

    /** A watering_events row as stored before V4, when every row was a completion. */
    private data class LegacyEvent(val id: String, val plantId: Long, val completedAtEpochMillis: Long)

    /** A watering_events row as stored from V4 on; the recorded date columns exist from V5. */
    private data class StoredEvent(
        val id: String,
        val plantId: Long,
        val occurredAtEpochMillis: Long,
        val kind: String,
        val recordedEpochDay: Long? = null,
        val recordedZoneId: String? = null,
    )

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

    /** Reads the V5 columns too; call only on a file at V5. */
    private fun readStoredEventsRaw(): List<StoredEvent> = withRawConnection { connection ->
        connection.prepare(
            "SELECT id, plant_id, occurred_at_epoch_ms, kind, recorded_epoch_day, recorded_zone_id FROM watering_events ORDER BY id",
        ).use { statement ->
            buildList {
                while (statement.step()) {
                    add(
                        StoredEvent(
                            statement.getText(0), statement.getLong(1), statement.getLong(2), statement.getText(3),
                            if (statement.isNull(4)) null else statement.getLong(4),
                            if (statement.isNull(5)) null else statement.getText(5),
                        ),
                    )
                }
            }
        }
    }

    /** Reads a file still at V4. */
    private fun readV4EventsRaw(): List<StoredEvent> = withRawConnection { connection ->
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

    private fun LegacyEvent.asCompleted() = WateringEvent(id, plantId, COMPLETED, completedAtEpochMillis, RecordedDate.Legacy)

    private fun LegacyEvent.asStoredCompleted() = StoredEvent(id, plantId, completedAtEpochMillis, "completed")

    private fun seoulEvent(id: String, plantId: Long, kind: WateringEventKind, occurredAtEpochMillis: Long) =
        WateringEvent(id, plantId, kind, occurredAtEpochMillis, recordedDateAt(occurredAtEpochMillis, TimeZone.of("Asia/Seoul")))

    /**
     * A V4 file: plants with an id gap, history of every kind (no recorded date yet) and one
     * schedule. SQL from schemas/.../4.json.
     */
    private fun seedV4(): Triple<List<Plant>, List<StoredEvent>, List<WateringSchedule>> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`occurred_at_epoch_ms` INTEGER NOT NULL, `kind` TEXT NOT NULL DEFAULT 'completed', PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                    "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '7d6819c4fc3e2fec295d0337ca02fdf0')",
            )
            for (name in listOf("몬스테라", "삭제될 식물", "스투키 🌵\n(거실)", "고무나무")) {
                connection.prepare("INSERT INTO plants (name) VALUES (?)").use { it.bindText(1, name); it.step() }
            }
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            val history = listOf(
                StoredEvent("e1", 1L, 1_797_300_000_000, "completed"),
                StoredEvent("e2", 1L, 1_797_350_000_000, "snoozed"),
                StoredEvent("e3", 1L, 1_797_400_000_000, "skipped"),
                StoredEvent("e4", 3L, 1_799_708_400_000, "completed"),
            )
            for (event in history) {
                connection.prepare("INSERT INTO watering_events (id, plant_id, occurred_at_epoch_ms, kind) VALUES (?, ?, ?, ?)").use {
                    it.bindText(1, event.id); it.bindLong(2, event.plantId); it.bindLong(3, event.occurredAtEpochMillis)
                    it.bindText(4, event.kind); it.step()
                }
            }
            connection.execSQL("INSERT INTO watering_schedules VALUES (1, 7, 20805)")
            connection.execSQL("PRAGMA user_version = 4")
        }
        return Triple(readPlantsRaw(), readV4EventsRaw(), readSchedulesRaw())
    }

    /** Test seeds only use the three kinds, whose stored values are their lowercase names. */
    private fun StoredEvent.asLegacy() =
        WateringEvent(id, plantId, WateringEventKind.valueOf(kind.uppercase()), occurredAtEpochMillis, RecordedDate.Legacy)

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

        assertEquals(LATEST_VERSION, userVersion())
    }

    @Test
    fun migratedV1PlantsAcceptEveryKindOfHistoryThatSurvivesReopening() = runBlocking {
        val monstera = seedV1().first()
        val events = listOf(
            seoulEvent("e1", monstera.id, COMPLETED, 1_797_300_000_000),
            seoulEvent("e2", monstera.id, SNOOZED, 1_797_350_000_000),
            seoulEvent("e3", monstera.id, SKIPPED, 1_797_400_000_000),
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

        assertEquals(LATEST_VERSION, userVersion())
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

        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(legacy.map { it.asStoredCompleted() }, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
    }

    @Test
    fun snoozesAndSkipsAddedAfterV3MigrationStayApartFromOldCompletionsAcrossReopening() = runBlocking {
        val (plants, legacy) = seedWithHistory(v3 = true)
        val monstera = plants.first()
        val snoozed = seoulEvent("e4", monstera.id, SNOOZED, 1_797_350_000_000)
        val skipped = seoulEvent("e5", monstera.id, SKIPPED, 1_797_500_000_000)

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

    @Test
    fun v4HistoryOfEveryKindKeepsCountInstantsAndKindAndBecomesLegacyAfterMigratingToV5() = runBlocking {
        val (plants, v4Events, schedules) = seedV4()
        assertEquals(4, v4Events.size)

        val v5 = openLatest()
        assertEquals(plants, PlantRepository(v5).getAll())
        val history = plants.flatMap { WateringRepository(v5).historyFor(it.id) }
        assertEquals(v4Events.map { it.asLegacy() }, history.sortedBy { it.id })
        assertEquals(schedules.single(), WateringScheduleRepository(v5).scheduleFor(1))
        // No date is presented as the recorded one: every legacy row says it is not fixed.
        history.forEach { assertFalse(it.historyDay(TimeZone.of("America/Los_Angeles")).isFixed) }
        v5.close()

        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(v4Events, readStoredEventsRaw()) // recorded_epoch_day and recorded_zone_id are NULL
        assertEquals(schedules, readSchedulesRaw())
    }

    @Test
    fun newRecordsAfterV5MigrationAreFixedWhileOldOnesStayLegacyAcrossReopening() = runBlocking {
        val (_, v4Events, _) = seedV4()
        val monstera = 1L
        val fresh = seoulEvent("e9", monstera, SKIPPED, 1_799_708_400_000)

        val first = openLatest()
        WateringRepository(first).record(fresh)
        first.close()

        val reopened = openLatest()
        val expected = v4Events.filter { it.plantId == monstera }.map { it.asLegacy() } + fresh
        assertEquals(expected, WateringRepository(reopened).historyFor(monstera))
        reopened.close()
        assertEquals(StoredEvent("e9", monstera, 1_799_708_400_000, "skipped", 20830, "Asia/Seoul"), readStoredEventsRaw().last())
    }

    @Test
    fun missingV4ToV5MigrationFailsWithoutTouchingV4Records() = runBlocking {
        val (plants, v4Events, schedules) = seedV4()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(v4Events, readV4EventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(4L, userVersion())
    }

    @Test
    fun rowWithHalfARecordedDateFailsLoudlyAndTheRowIsKept() = runBlocking {
        val monstera = seedV1().first()
        openLatest().apply { PlantRepository(this).getAll() }.close()
        withRawConnection {
            it.execSQL(
                "INSERT INTO watering_events (id, plant_id, occurred_at_epoch_ms, kind, recorded_epoch_day) " +
                    "VALUES ('e1', ${monstera.id}, 1, 'completed', 0)",
            )
        }

        val db = openLatest()
        assertFailsWith<IllegalStateException> { WateringRepository(db).historyFor(monstera.id) }
        db.close()

        assertEquals(listOf(StoredEvent("e1", monstera.id, 1, "completed", 0, null)), readStoredEventsRaw())
    }

    /**
     * A V5 file: plants with an id gap, legacy and fixed history and one schedule. SQL from
     * schemas/.../5.json.
     */
    private fun seedV5(): Triple<List<Plant>, List<StoredEvent>, List<WateringSchedule>> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`occurred_at_epoch_ms` INTEGER NOT NULL, `kind` TEXT NOT NULL DEFAULT 'completed', " +
                    "`recorded_epoch_day` INTEGER, `recorded_zone_id` TEXT, PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                    "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'b5f35eb655410b35c9bb062b9a1503eb')",
            )
            for (name in listOf("몬스테라", "삭제될 식물", "스투키 🌵\n(거실)", "고무나무")) {
                connection.prepare("INSERT INTO plants (name) VALUES (?)").use { it.bindText(1, name); it.step() }
            }
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            connection.execSQL("INSERT INTO watering_events VALUES ('e1', 1, 1797300000000, 'completed', NULL, NULL)")
            connection.execSQL("INSERT INTO watering_events VALUES ('e2', 3, 1799708400000, 'skipped', 20830, 'Asia/Seoul')")
            connection.execSQL("INSERT INTO watering_schedules VALUES (1, 7, 20805)")
            connection.execSQL("PRAGMA user_version = 5")
        }
        return Triple(readPlantsRaw(), readStoredEventsRaw(), readSchedulesRaw())
    }

    @Test
    fun v5RecordsAreKeptAndPlantsHaveNoLocationAfterMigratingToV6() = runBlocking {
        val (plants, events, schedules) = seedV5()
        assertEquals(listOf(1L, 3L, 4L), plants.map { it.id })
        assertEquals(2, events.size)

        val v6 = openLatest()
        val migrated = PlantRepository(v6).getAll()
        assertEquals(plants, migrated)
        migrated.forEach { assertNull(it.location) }
        assertEquals(schedules.single(), WateringScheduleRepository(v6).scheduleFor(1))
        assertEquals(schedules, WateringScheduleRepository(v6).getAll())
        v6.close()

        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
    }

    @Test
    fun locationAddedAfterV6MigrationSurvivesReopeningAndOtherPlantsStayUntouched() = runBlocking {
        val (plants, events, _) = seedV5()
        val stucky = plants[1]

        val first = openLatest()
        PlantRepository(first).update(stucky.copy(name = "스투키", location = "베란다"))
        first.close()

        val reopened = openLatest()
        assertEquals(
            listOf(plants[0], Plant(stucky.id, "스투키", "베란다"), plants[2]),
            PlantRepository(reopened).getAll(),
        )
        reopened.close()
        assertEquals(events, readStoredEventsRaw())
    }

    @Test
    fun missingV5ToV6MigrationFailsWithoutTouchingV5Records() = runBlocking {
        val (plants, events, schedules) = seedV5()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(5L, userVersion())
    }

    /** Reads the V7 columns of every event; call only on a file at V7. */
    private fun readV7ColumnsRaw(): List<List<Long?>> = withRawConnection { connection ->
        connection.prepare(
            "SELECT closed_due_epoch_day, due_after_epoch_day, canceled_at_epoch_ms, corrected_at_epoch_ms " +
                "FROM watering_events ORDER BY id",
        ).use { statement ->
            buildList { while (statement.step()) add((0..3).map { if (statement.isNull(it)) null else statement.getLong(it) }) }
        }
    }

    /**
     * A V6 file: plants with an id gap and a location, legacy and fixed history of each kind and a
     * schedule due 2027-01-12 (20830). SQL from schemas/.../6.json.
     */
    private fun seedV6(): Triple<List<Plant>, List<StoredEvent>, List<WateringSchedule>> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `location` TEXT)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`occurred_at_epoch_ms` INTEGER NOT NULL, `kind` TEXT NOT NULL DEFAULT 'completed', " +
                    "`recorded_epoch_day` INTEGER, `recorded_zone_id` TEXT, PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                    "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'db8c1da45136f5907339c70db2edbbdb')",
            )
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('몬스테라', '거실')")
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('삭제될 식물', NULL)")
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('스투키', NULL)")
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            connection.execSQL("INSERT INTO watering_events VALUES ('e1', 1, 1797300000000, 'completed', NULL, NULL)")
            connection.execSQL("INSERT INTO watering_events VALUES ('e2', 1, 1799622000000, 'snoozed', 20829, 'Asia/Seoul')")
            connection.execSQL("INSERT INTO watering_events VALUES ('e3', 3, 1799708400000, 'skipped', 20830, 'Asia/Seoul')")
            connection.execSQL("INSERT INTO watering_schedules VALUES (1, 3, 20830)")
            connection.execSQL("PRAGMA user_version = 6")
        }
        return Triple(readPlantsRaw(), readStoredEventsRaw(), readSchedulesRaw())
    }

    @Test
    fun v6RecordsAreKeptUnchangedAndOldEventsAreNotEditableAfterMigratingToV7() = runBlocking {
        val (plants, events, schedules) = seedV6()
        assertEquals(listOf(1L, 3L), plants.map { it.id })
        assertEquals(3, events.size)

        val v7 = openLatest()
        assertEquals(listOf(Plant(1, "몬스테라", "거실"), Plant(3, "스투키")), PlantRepository(v7).getAll())
        assertEquals(schedules, WateringScheduleRepository(v7).getAll())
        val watering = WateringRepository(v7)
        assertEquals(
            listOf(
                WateringEvent("e1", 1, COMPLETED, 1_797_300_000_000, RecordedDate.Legacy),
                WateringEvent("e2", 1, SNOOZED, 1_799_622_000_000, RecordedDate.Fixed(20829, "Asia/Seoul")),
            ),
            watering.historyFor(1),
        )
        // Which due date an old row closed is unknown, so it cannot be corrected or canceled.
        assertNull(watering.editableEvent(1))
        assertEquals(EditResult.Refused(EditRefusal.UNKNOWN_CLOSED_DUE), watering.cancel("e2", 1))
        assertEquals(EditResult.Refused(EditRefusal.UNKNOWN_CLOSED_DUE), watering.correct("e3", COMPLETED, 1))
        v7.close()

        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(List(3) { listOf<Long?>(null, null, null, null) }, readV7ColumnsRaw())
    }

    @Test
    fun wateringClosedAfterV7MigrationIsEditableAndOldRowsStayUntouched() = runBlocking {
        val (_, events, _) = seedV6()
        val seoul = TimeZone.of("Asia/Seoul")
        val tap = 1_799_708_400_000 // 2027-01-12 08:00 in Seoul

        val first = openLatest()
        val closed = WateringRepository(first).close(1, 20830, COMPLETED, "e9", tap, seoul)
        assertEquals(20833L, (closed as CloseResult.Closed).nextDueEpochDay)
        assertEquals("e9", WateringRepository(first).editableEvent(1)?.id)
        assertEquals(EditResult.Done(20830), WateringRepository(first).cancel("e9", tap + 1))
        first.close()

        val reopened = openLatest()
        assertEquals(listOf("e1", "e2", "e9"), WateringRepository(reopened).historyFor(1).map { it.id })
        assertEquals(20830L, WateringScheduleRepository(reopened).scheduleFor(1)?.nextDueEpochDay)
        reopened.close()
        assertEquals(events, readStoredEventsRaw().filter { it.id != "e9" })
        assertEquals(listOf<Long?>(20830, 20833, tap + 1, null), readV7ColumnsRaw().last())
    }

    @Test
    fun missingV6ToV7MigrationFailsWithoutTouchingV6Records() = runBlocking {
        val (plants, events, schedules) = seedV6()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(6L, userVersion())
    }

    /**
     * A V7 file: plants with an id gap, legacy, fixed and closed (V7 columns set, one canceled)
     * history and a schedule. SQL from schemas/.../7.json.
     */
    private fun seedV7(): Triple<List<Plant>, List<StoredEvent>, List<WateringSchedule>> {
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `plants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `location` TEXT)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`occurred_at_epoch_ms` INTEGER NOT NULL, `kind` TEXT NOT NULL DEFAULT 'completed', " +
                    "`recorded_epoch_day` INTEGER, `recorded_zone_id` TEXT, `closed_due_epoch_day` INTEGER, " +
                    "`due_after_epoch_day` INTEGER, `canceled_at_epoch_ms` INTEGER, `corrected_at_epoch_ms` INTEGER, " +
                    "PRIMARY KEY(`id`), FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                    "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '7864c6b472b7f80cb36ef15eb3dbb3c4')",
            )
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('몬스테라', '거실')")
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('삭제될 식물', NULL)")
            connection.execSQL("INSERT INTO plants (name, location) VALUES ('스투키', NULL)")
            connection.execSQL("DELETE FROM plants WHERE name = '삭제될 식물'")
            connection.execSQL("INSERT INTO watering_events VALUES ('e1', 1, 1797300000000, 'completed', NULL, NULL, NULL, NULL, NULL, NULL)")
            connection.execSQL(
                "INSERT INTO watering_events VALUES ('e2', 1, 1799708400000, 'snoozed', 20830, 'Asia/Seoul', 20830, 20831, NULL, 1799708500000)",
            )
            connection.execSQL(
                "INSERT INTO watering_events VALUES ('e3', 3, 1799708400000, 'completed', 20830, 'Asia/Seoul', 20830, 20833, 1799708600000, NULL)",
            )
            connection.execSQL("INSERT INTO watering_schedules VALUES (1, 3, 20831)")
            connection.execSQL("INSERT INTO watering_schedules VALUES (3, 3, 20830)")
            connection.execSQL("PRAGMA user_version = 7")
        }
        return Triple(readPlantsRaw(), readStoredEventsRaw(), readSchedulesRaw())
    }

    private fun countRows(table: String): Long = withRawConnection { connection ->
        connection.prepare("SELECT COUNT(*) FROM `$table`").use { it.step(); it.getLong(0) }
    }

    @Test
    fun v7RecordsAreKeptUnchangedAndGrowthTablesStartEmptyAfterMigratingToV8() = runBlocking {
        val (plants, events, schedules) = seedV7()
        val v7Columns = readV7ColumnsRaw()
        assertEquals(listOf(1L, 3L), plants.map { it.id })

        val v8 = openLatest()
        assertEquals(listOf(Plant(1, "몬스테라", "거실"), Plant(3, "스투키")), PlantRepository(v8).getAll())
        assertEquals(schedules, WateringScheduleRepository(v8).getAll())
        val watering = WateringRepository(v8)
        assertEquals(listOf("e1", "e2"), watering.historyFor(1).map { it.id })
        assertEquals("e2", watering.editableEvent(1)?.id, "a V7 event stays editable after V8")
        assertEquals(emptyList(), GrowthRepository(v8).recordsFor(1))
        assertEquals(emptyList(), GrowthRepository(v8).recordsFor(3))
        v8.close()

        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(v7Columns, readV7ColumnsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(0L, countRows("growth_records"))
        assertEquals(0L, countRows("growth_photos"))
    }

    @Test
    fun growthRecordsAddedAfterV8MigrationStayPerPlantAcrossReopeningAndWateringIsUntouched() = runBlocking {
        val (plants, events, schedules) = seedV7()

        val first = openLatest()
        val growth = GrowthRepository(first)
        growth.save("g-1", 1, 20830, "새 잎 2장", GrowthPhoto("p-1", "content://media/picker/0/1", "image/jpeg", 2048, 5), 10)
        growth.save("g-2", 3, 20829, "스투키 분갈이", null, 20)
        first.close()

        val reopened = openLatest()
        assertEquals(
            listOf(GrowthRecord("g-1", 1, 20830, "새 잎 2장", GrowthPhoto("p-1", "content://media/picker/0/1", "image/jpeg", 2048, 5), 10)),
            GrowthRepository(reopened).recordsFor(1),
        )
        assertEquals(listOf("g-2"), GrowthRepository(reopened).recordsFor(3).map { it.id })
        reopened.close()
        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(1L, countRows("growth_photos"))
    }

    @Test
    fun missingV7ToV8MigrationFailsWithoutTouchingV7Records() = runBlocking {
        val (plants, events, schedules) = seedV7()
        val v7Columns = readV7ColumnsRaw()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(plants, readPlantsRaw())
        assertEquals(events, readStoredEventsRaw())
        assertEquals(v7Columns, readV7ColumnsRaw())
        assertEquals(schedules, readSchedulesRaw())
        assertEquals(7L, userVersion())
    }

    /** Every row of [table] as text, columns in table order, rows by rowid: the bytes a migration must not change. */
    private fun rowsRaw(table: String): List<List<String?>> = withRawConnection { connection ->
        connection.prepare("SELECT * FROM `$table` ORDER BY rowid").use { statement ->
            buildList {
                while (statement.step()) {
                    add((0 until statement.getColumnCount()).map { if (statement.isNull(it)) null else statement.getText(it) })
                }
            }
        }
    }

    private val v8Tables = listOf("plants", "watering_events", "watering_schedules", "growth_records", "growth_photos")

    /**
     * A V8 file as the last release before account partitions left it: plants with an id gap,
     * legacy and closed history, a schedule, growth records with and without a photo. SQL from
     * schemas/.../8.json.
     */
    private fun seedV8(): Map<String, List<List<String?>>> {
        seedV7()
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `growth_records` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`epoch_day` INTEGER NOT NULL, `memo` TEXT NOT NULL, `created_at_epoch_ms` INTEGER NOT NULL, " +
                    "`updated_at_epoch_ms` INTEGER, PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_growth_records_plant_id` ON `growth_records` (`plant_id`)")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `growth_photos` (`id` TEXT NOT NULL, `record_id` TEXT NOT NULL, " +
                    "`source_uri` TEXT NOT NULL, `mime_type` TEXT, `byte_size` INTEGER NOT NULL, " +
                    "`added_at_epoch_ms` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                    "FOREIGN KEY(`record_id`) REFERENCES `growth_records`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
            )
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_growth_photos_record_id` ON `growth_photos` (`record_id`)")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'c87bfb9cd2f5e527452951c207466b17')",
            )
            connection.execSQL("INSERT INTO growth_records VALUES ('g-1', 1, 20830, '새 잎 2장', 1799708400000, NULL)")
            connection.execSQL("INSERT INTO growth_records VALUES ('g-2', 3, 20829, '', 1799708500000, 1799708600000)")
            connection.execSQL(
                "INSERT INTO growth_photos VALUES ('p-1', 'g-2', 'content://media/picker/0/7', 'image/jpeg', 2048, 1799708500000)",
            )
            connection.execSQL("PRAGMA user_version = 8")
        }
        return v8Tables.associateWith(::rowsRaw)
    }

    @Test
    fun v8RecordsAreKeptAndGoToTheFirstAccountThatSignsInAfterMigratingToV9() = runBlocking {
        val v8 = seedV8()
        assertEquals(listOf("1", "3"), v8.getValue("plants").map { it[0] })

        val v9 = openLatest()
        // No account is active after the migration, so everything shows as before.
        val partitions = AccountPartitions(v9)
        assertEquals(Partition.Guest, partitions.active())
        val plants = PlantRepository(v9).getAll()
        assertEquals(listOf(Plant(1, "몬스테라", "거실"), Plant(3, "스투키")), plants)
        val watering = WateringRepository(v9)
        val growth = GrowthRepository(v9)
        val schedules = WateringScheduleRepository(v9).getAll()
        val history = plants.associate { it.id to watering.historyFor(it.id) }
        val records = plants.associate { it.id to growth.recordsFor(it.id) }
        assertEquals(listOf("e1", "e2"), history.getValue(1).map { it.id })
        assertEquals(listOf("e3"), history.getValue(3).map { it.id })
        assertEquals("p-1", records.getValue(3).single().photo?.id)

        // The first account to sign in takes all of it over (AB-1); the next one sees none of it.
        assertEquals(2, partitions.signedIn("user-a"))
        assertEquals(plants, PlantRepository(v9).getAll())
        assertEquals(schedules, WateringScheduleRepository(v9).getAll())
        assertEquals(history, plants.associate { it.id to watering.historyFor(it.id) })
        assertEquals(records, plants.associate { it.id to growth.recordsFor(it.id) })
        assertEquals("e2", watering.editableEvent(1)?.id, "a V8 event stays editable for its account")
        partitions.show(Partition.Guest)
        assertEquals(0, partitions.signedIn("user-b"))
        assertEquals(emptyList(), PlantRepository(v9).getAll())
        assertEquals(emptyList(), WateringScheduleRepository(v9).getAll())
        assertEquals(emptyList(), watering.historyFor(1))
        assertEquals(emptyList(), growth.recordsFor(3))
        v9.close()

        // On disk every V8 value is unchanged; plants only gained their owner.
        assertEquals(LATEST_VERSION, userVersion())
        assertEquals(v8.getValue("plants").map { it + "user-a" }, rowsRaw("plants"))
        (v8Tables - "plants").forEach { assertEquals(v8.getValue(it), rowsRaw(it), it) }
        assertEquals(listOf(listOf("0", "user-b")), rowsRaw("active_account"))
    }

    @Test
    fun recordsAddedAfterV9MigrationStayWithTheirAccountAcrossReopening() = runBlocking {
        val v8 = seedV8()
        val first = openLatest()
        AccountPartitions(first).signedIn("user-a")
        val added = PlantRepository(first).add("고무나무")
        first.close()

        val reopened = openLatest()
        assertEquals(Partition.Account("user-a"), AccountPartitions(reopened).active())
        assertEquals(listOf("몬스테라", "스투키", "고무나무"), PlantRepository(reopened).getAll().map { it.name })
        AccountPartitions(reopened).signedIn("user-b")
        assertNull(PlantRepository(reopened).get(added.id))
        reopened.close()
        (v8Tables - "plants").forEach { assertEquals(v8.getValue(it), rowsRaw(it), it) }
    }

    @Test
    fun missingV8ToV9MigrationFailsWithoutTouchingV8Records() = runBlocking {
        val v8 = seedV8()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(8L, userVersion())
        v8Tables.forEach { assertEquals(v8.getValue(it), rowsRaw(it), it) }
    }

    private val v9Tables = v8Tables + "active_account"

    /**
     * A V9 file as account partitions left it: plant 1 and its records belong to user-a, plant 3
     * and its records to user-b, user-a is shown. SQL from schemas/.../9.json.
     */
    private fun seedV9(): Map<String, List<List<String?>>> {
        seedV8()
        withRawConnection { connection ->
            connection.execSQL("ALTER TABLE `plants` ADD COLUMN `user_id` TEXT")
            connection.execSQL("CREATE TABLE IF NOT EXISTS `active_account` (`slot` INTEGER NOT NULL, `user_id` TEXT, PRIMARY KEY(`slot`))")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'f94d916a3366f3c4dac4cf64c06b0e32')",
            )
            connection.execSQL("UPDATE plants SET user_id = 'user-a' WHERE id = 1")
            connection.execSQL("UPDATE plants SET user_id = 'user-b' WHERE id = 3")
            connection.execSQL("INSERT INTO active_account VALUES (0, 'user-a')")
            connection.execSQL("PRAGMA user_version = 9")
        }
        return v9Tables.associateWith(::rowsRaw)
    }

    @Test
    fun v9RecordsAreKeptAndEachAccountsRecordsGoToItsOwnQueueAfterMigratingToV10() = runBlocking {
        val v9 = seedV9()
        val v10 = openLatest()
        val partitions = AccountPartitions(v10)
        assertEquals(Partition.Account("user-a"), partitions.active())
        assertEquals(listOf(Plant(1, "몬스테라", "거실")), PlantRepository(v10).getAll())
        assertEquals(listOf("e1", "e2"), WateringRepository(v10).historyFor(1).map { it.id })
        assertEquals(0L, countRows("sync_queue"), "the queue starts empty")
        assertEquals(0L, countRows("sync_rows"))

        // Signing in queues the account's records that never went to the server, parents first.
        val serverA = FakeSyncServer(session = "user-a")
        val queueA = ChangeQueue(v10, serverA, MemoryPhotoFiles()) { 1799708400000 }
        partitions.signedIn("user-a")
        assertEquals(5, queueA.count("user-a"))
        assertEquals(0, queueA.count("user-b"), "user-b's records wait for user-b")
        partitions.signedIn("user-a")
        assertEquals(5, queueA.count("user-a"), "queued once")
        assertEquals(0, queueA.send("user-a"))
        assertEquals(
            listOf("plants", "watering_schedules", "care_events", "care_events", "growth_records"),
            serverA.received.map { it.second.getValue("table_name").toString().trim('"') },
        )
        val legacy = serverA.rowsOf("care_events").single { it.getValue("recorded_on") is kotlinx.serialization.json.JsonNull }
        assertEquals(serverTime(1797300000000), legacy.getValue("occurred_at").toString().trim('"'), "e1, recorded before V5")
        assertTrue(legacy.getValue("recorded_zone_id") is kotlinx.serialization.json.JsonNull, "a V4 event keeps its unknown date")

        partitions.show(Partition.Guest)
        partitions.signedIn("user-b")
        val serverB = FakeSyncServer(session = "user-b")
        // V9 kept photo p-1 on the device only; signing in sends it too, its file first (docs/photo-storage.md).
        val filesB = MemoryPhotoFiles().apply { files["p-1"] = ByteArray(2048) { 7 } }
        assertEquals(0, ChangeQueue(v10, serverB, filesB) { 1799708400000 }.send("user-b"))
        assertEquals(listOf("스투키"), serverB.rowsOf("plants").map { it.getValue("name").toString().trim('"') })
        assertEquals(
            listOf("plants", "watering_schedules", "care_events", "growth_records", "growth_photos"),
            serverB.received.map { it.second.getValue("table_name").toString().trim('"') },
            "plant, schedule, its canceled event, the growth record, then the photo's metadata",
        )
        val photo = serverB.rowsOf("growth_photos").single()
        assertEquals(listOf("user-b/${photo.getValue("id").toString().trim('"')}"), serverB.objects.keys.toList(), "the photo's one object")
        assertEquals(2048, serverB.objects.values.single().size)
        assertTrue(serverA.received.none { it.second.toString().contains("스투키") }, "nothing of user-b went with user-a")
        v10.close()

        // On disk every V9 value is unchanged; only the shown account moved.
        assertEquals(LATEST_VERSION, userVersion())
        (v9Tables - "active_account").forEach { assertEquals(v9.getValue(it), rowsRaw(it), it) }
        assertEquals(listOf(listOf("0", "user-b")), rowsRaw("active_account"))
    }

    @Test
    fun missingV9ToV10MigrationFailsWithoutTouchingV9Records() = runBlocking {
        val v9 = seedV9()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
            )
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(9L, userVersion(), "still the V9 file")
        v9Tables.forEach { assertEquals(v9.getValue(it), rowsRaw(it), it) }
    }

    private val v10Tables = v9Tables + "sync_rows" + "sync_queue"

    private val plantServerId = "aaaaaaaa-0000-4000-8000-000000000001"
    private val noteServerId = "dddddddd-0000-4000-8000-000000000004"
    private val noteDate = kotlinx.datetime.LocalDate.fromEpochDays(20830).toString()

    /** g-1 as the server kept it when the V10 app's change of it met another device's (CF-1). */
    private fun noteOnServer(memo: String, version: Int) =
        """{"id": "$noteServerId", "user_id": "user-a", "plant_id": "$plantServerId", "record_date": "$noteDate", "memo": "$memo", """ +
            """"client_created_at": "2027-01-11T23:00:00+00:00", "client_updated_at": null, "server_version": $version, "deleted_at": null}"""

    /**
     * A V10 file as the change queue left it: user-a's plant 1 waiting to be sent for the first time,
     * and its growth record g-1 known at version 1 with a change the server answered with a conflict.
     * SQL from schemas/.../10.json.
     */
    private fun seedV10(): Map<String, List<List<String?>>> {
        seedV9()
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_rows` (`table_name` TEXT NOT NULL, `local_id` TEXT NOT NULL, " +
                    "`server_id` TEXT NOT NULL, `server_version` INTEGER, PRIMARY KEY(`table_name`, `local_id`))",
            )
            connection.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_rows_table_name_server_id` ON `sync_rows` (`table_name`, `server_id`)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_queue` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`user_id` TEXT NOT NULL, `table_name` TEXT NOT NULL, `local_id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`request_id` TEXT NOT NULL, `request` TEXT, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                    "`next_attempt_at_epoch_ms` INTEGER NOT NULL, `answer` TEXT)",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_user_id` ON `sync_queue` (`user_id`)")
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sync_queue_table_name_local_id` ON `sync_queue` (`table_name`, `local_id`)",
            )
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'f82e85fbd9c8d6659dd1d25227605bee')",
            )
            connection.execSQL("INSERT INTO sync_rows VALUES ('plants', '1', '$plantServerId', NULL)")
            connection.execSQL("INSERT INTO sync_rows VALUES ('growth_records', 'g-1', '$noteServerId', 1)")
            connection.execSQL(
                "INSERT INTO sync_queue VALUES (1, 'user-a', 'plants', '1', 1, 'bbbbbbbb-0000-4000-8000-000000000001', " +
                    "NULL, 'waiting', 0, 0, NULL)",
            )
            val request = """{"table_name": "growth_records", "op": "upsert", "base_version": 1, "row_data": ${noteOnServer("새 잎 2장", 1)}}"""
            val answer = """{"status": "conflict", "server_version": 2, "row": ${noteOnServer("새 잎 3장", 2)}}"""
            connection.execSQL(
                "INSERT INTO sync_queue VALUES (2, 'user-a', 'growth_records', 'g-1', 1, 'bbbbbbbb-0000-4000-8000-000000000002', " +
                    "'$request', 'conflict', 1, 0, '$answer')",
            )
            connection.execSQL("PRAGMA user_version = 10")
        }
        return v10Tables.associateWith(::rowsRaw)
    }

    @Test
    fun v10QueueIsKeptAsWritesAndItsConflictCanBePickedAfterMigratingToV11() = runBlocking {
        val v10 = seedV10()
        assertEquals(2, v10.getValue("sync_queue").size)

        val v11 = openLatest()
        val server = FakeSyncServer(session = "user-a")
        val queue = ChangeQueue(v11, server, MemoryPhotoFiles()) { 1799708400000 }
        assertEquals(2, queue.count("user-a"), "both changes still wait")

        // The change waiting from V10 goes out as the write it was; the conflict stays for the user.
        assertEquals(1, queue.send("user-a"))
        assertEquals(listOf("plants" to "upsert"), server.received.map { (_, request) ->
            request.getValue("table_name").toString().trim('"') to request.getValue("op").toString().trim('"')
        })
        val conflict = SyncConflicts(v11).forPlant(1).single()
        assertEquals(RecordValues.GrowthValues(20830, "새 잎 2장"), conflict.mine)
        assertEquals(RecordValues.GrowthValues(20830, "새 잎 3장"), conflict.theirs)
        assertTrue(SyncConflicts(v11).resolve(conflict, ConflictChoice.THEIRS))
        assertEquals("새 잎 3장", GrowthRepository(v11).recordsFor(1).single { it.id == "g-1" }.memo)
        assertEquals(0, queue.count("user-a"))
        v11.close()

        // On disk the records are those of V10 but the one note the user replaced; the queue gained only op.
        assertEquals(LATEST_VERSION, userVersion())
        (v8Tables - "growth_records").forEach { assertEquals(v10.getValue(it), rowsRaw(it), it) }
        assertEquals(
            v10.getValue("growth_records").map { if (it[0] == "g-1") it.toMutableList().also { row -> row[3] = "새 잎 3장" } else it },
            rowsRaw("growth_records"),
        )
    }

    @Test
    fun v10RowsOnlyGainTheQueueOpAndAnEmptyObjectPathAfterMigratingToV12() = runBlocking {
        val v10 = seedV10()
        val latest = openLatest()
        assertEquals(Partition.Account("user-a"), AccountPartitions(latest).active())
        latest.close()
        assertEquals(LATEST_VERSION, userVersion())
        v10Tables.forEach { table ->
            val expected = when (table) {
                "sync_queue" -> v10.getValue(table).map { it + "upsert" + null } // V11 op, V13 revived_version
                "sync_rows" -> v10.getValue(table).map { it + null } // V12
                else -> v10.getValue(table)
            }
            assertEquals(expected, rowsRaw(table), table)
        }
    }

    @Test
    fun missingV10ToV11MigrationFailsWithoutTouchingV10Records() = runBlocking {
        val v10 = seedV10()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                MIGRATION_9_10,
            )
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(10L, userVersion(), "still the V10 file")
        v10Tables.forEach { assertEquals(v10.getValue(it), rowsRaw(it), it) }
    }

    private val photoServerId = "63000000-0000-4000-8000-0000000000b1"
    private val eventServerId = "eeeeeeee-0000-4000-8000-000000000002"

    /**
     * A V11 file as the photo queue and CF-4 left it: user-b's plant 3, its growth record g-2 and
     * photo p-1 on the server (this device uploaded p-1); user-a's plant 1 on the server at version 1
     * with a change waiting, and the deletion (op delete) of its watering record e2, which this
     * device already took off, waiting after it. SQL from schemas/.../11.json.
     */
    private fun seedV11(): Map<String, List<List<String?>>> {
        seedV9()
        withRawConnection { connection ->
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_rows` (`table_name` TEXT NOT NULL, `local_id` TEXT NOT NULL, " +
                    "`server_id` TEXT NOT NULL, `server_version` INTEGER, PRIMARY KEY(`table_name`, `local_id`))",
            )
            connection.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_rows_table_name_server_id` ON `sync_rows` (`table_name`, `server_id`)",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_queue` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`user_id` TEXT NOT NULL, `table_name` TEXT NOT NULL, `local_id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                    "`request_id` TEXT NOT NULL, `request` TEXT, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                    "`next_attempt_at_epoch_ms` INTEGER NOT NULL, `answer` TEXT, `op` TEXT NOT NULL DEFAULT 'upsert')",
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_user_id` ON `sync_queue` (`user_id`)")
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sync_queue_table_name_local_id` ON `sync_queue` (`table_name`, `local_id`)",
            )
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '6d030f8975d72dad47cca18584fcb15a')",
            )
            connection.execSQL("INSERT INTO sync_rows VALUES ('plants', '3', '61000000-0000-4000-8000-0000000000b3', 1)")
            connection.execSQL("INSERT INTO sync_rows VALUES ('growth_records', 'g-2', '62000000-0000-4000-8000-0000000000b2', 1)")
            connection.execSQL("INSERT INTO sync_rows VALUES ('growth_photos', 'p-1', '$photoServerId', 1)")
            connection.execSQL("INSERT INTO sync_rows VALUES ('plants', '1', '$plantServerId', 1)")
            connection.execSQL("INSERT INTO sync_rows VALUES ('care_events', 'e2', '$eventServerId', 1)")
            connection.execSQL("DELETE FROM watering_events WHERE id = 'e2'")
            connection.execSQL(
                "INSERT INTO sync_queue VALUES (1, 'user-a', 'plants', '1', 1, 'bbbbbbbb-0000-4000-8000-000000000011', " +
                    "NULL, 'waiting', 0, 0, NULL, 'upsert')",
            )
            connection.execSQL(
                "INSERT INTO sync_queue VALUES (2, 'user-a', 'care_events', 'e2', 1, 'bbbbbbbb-0000-4000-8000-000000000012', " +
                    "NULL, 'waiting', 0, 0, NULL, 'delete')",
            )
            connection.execSQL("PRAGMA user_version = 11")
        }
        return v10Tables.associateWith(::rowsRaw)
    }

    @Test
    fun v11RowsOnlyGainAnEmptyObjectPathAndKnownPhotosStayAtTheirOwnPathAfterMigratingToV12() = runBlocking {
        val v11 = seedV11()
        assertEquals(listOf("upsert", "delete"), v11.getValue("sync_queue").map { it.last() })
        val v12 = openLatest()
        assertEquals(Partition.Account("user-a"), AccountPartitions(v12).active())
        assertEquals(2, ChangeQueue(v12, FakeSyncServer(session = null), MemoryPhotoFiles()) { 1799708400000 }.count("user-a"))
        val known = v12.syncDao().row("growth_photos", "p-1")
        assertNull(known?.objectPath, "this device uploaded it: no path from the server")
        assertEquals("user-b/$photoServerId", known?.photoPath("user-b"), "so it is where this device put it")
        assertEquals(
            listOf(ServerPhotoRef("p-1", photoServerId, 2048, null)),
            v12.syncDao().serverPhotos("user-b"),
            "its file still comes from that path on a new pull",
        )
        v12.close()

        // On disk every V11 value is unchanged, the queue's op included; sync_rows only gained object_path,
        // and the queue only an empty revived_version (V13).
        assertEquals(LATEST_VERSION, userVersion())
        v10Tables.forEach { table ->
            val expected = if (table == "sync_rows" || table == "sync_queue") v11.getValue(table).map { it + null } else v11.getValue(table)
            assertEquals(expected, rowsRaw(table), table)
        }
    }

    @Test
    fun v11WaitingDeletionStillGoesOutAsADeleteAfterMigratingToV12() = runBlocking {
        seedV11()
        val v12 = openLatest()
        // The server has plant 1 and watering record e2 at version 1, as the V11 app last saw them.
        val server = FakeSyncServer(session = "user-a")
        val plant = """{"id": "$plantServerId", "user_id": "user-a", "name": "몬스테라", "location": "거실"}"""
        val event = """{"id": "$eventServerId", "user_id": "user-a", "plant_id": "$plantServerId", "kind": "snoozed", """ +
            """"occurred_at": "2027-01-11T15:00:00Z"}"""
        listOf("plants" to plant, "care_events" to event).forEachIndexed { index, (table, row) ->
            val request = Json.parseToJsonElement("""{"table_name": "$table", "op": "upsert", "base_version": null, "row_data": $row}""")
            assertTrue(assertIs<WriteOutcome.Answered>(server.write("seed-$index", request.jsonObject)).applied)
        }
        val queue = ChangeQueue(v12, server, MemoryPhotoFiles()) { 1799708400000 }

        assertEquals(0, queue.send("user-a"))
        assertEquals(
            listOf("plants" to "upsert", "care_events" to "delete"),
            server.received.drop(2).map { (_, request) ->
                request.getValue("table_name").jsonPrimitive.content to request.getValue("op").jsonPrimitive.content
            },
            "the V11 deletion is still a deletion",
        )
        val tombstone = server.rowsOf("care_events").single()
        assertEquals(eventServerId, tombstone.getValue("id").jsonPrimitive.content)
        assertFalse(tombstone.getValue("deleted_at") is kotlinx.serialization.json.JsonNull, "e2 is a tombstone on the server")
        assertNull(v12.syncDao().row("care_events", "e2"), "the deleted record is forgotten once the server deleted it")
        assertEquals(listOf("e1"), WateringRepository(v12).historyFor(1).map { it.id })
        v12.close()
    }

    @Test
    fun missingV11ToV12MigrationFailsWithoutTouchingV11Records() = runBlocking {
        val v11 = seedV11()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                MIGRATION_9_10, MIGRATION_10_11,
            )
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(11L, userVersion(), "still the V11 file")
        v10Tables.forEach { assertEquals(v11.getValue(it), rowsRaw(it), it) }
    }

    private val careTables = listOf("care_schedules", "care_completions")

    /**
     * A V12 file as the photo path left it: [seedV11]'s records and queue, and the server's object
     * path of photo p-1, which the server listed under another name. SQL from schemas/.../12.json.
     */
    private fun seedV12(): Map<String, List<List<String?>>> {
        seedV11()
        withRawConnection { connection ->
            connection.execSQL("ALTER TABLE `sync_rows` ADD COLUMN `object_path` TEXT")
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '1d7e190b2cee5959b99314878353ad95')",
            )
            connection.execSQL("UPDATE sync_rows SET object_path = 'user-b/$photoServerId.jpg' WHERE local_id = 'p-1'")
            connection.execSQL("PRAGMA user_version = 12")
        }
        return v10Tables.associateWith(::rowsRaw)
    }

    /** Fertilizing of plant [plantId] every 30 days, due [due]: saved, then marked done on [due] at noon in Seoul. */
    private suspend fun fertilizeOnDue(db: LeafdamDatabase, plantId: Long, due: Long, id: String): CareCloseResult {
        val care = CareRepository(db)
        care.saveSchedule(CareSchedule(plantId, CareType.FERTILIZING, 30, due))
        val noon = kotlinx.datetime.LocalDate.fromEpochDays(due).atStartOfDayIn(seoul).toEpochMilliseconds() + 12 * 3_600_000
        return care.complete(plantId, CareType.FERTILIZING, due, id, noon, seoul)
    }

    private val seoul = TimeZone.of("Asia/Seoul")

    @Test
    fun v12RecordsAreKeptAndCareTablesStartEmptyAfterMigratingToV13() = runBlocking {
        val v12 = seedV12()
        assertEquals("user-b/$photoServerId.jpg", v12.getValue("sync_rows").single { it[1] == "p-1" }[4])

        val v13 = openLatest()
        assertEquals(Partition.Account("user-a"), AccountPartitions(v13).active())
        assertEquals(2, ChangeQueue(v13, FakeSyncServer(session = null), MemoryPhotoFiles()) { 1799708400000 }.count("user-a"))
        assertEquals(emptyList(), CareRepository(v13).schedules())
        assertEquals(emptyList(), CareRepository(v13).historyFor(1))
        assertEquals("user-b/$photoServerId.jpg", v13.syncDao().row("growth_photos", "p-1")?.photoPath("user-b"))
        v13.close()

        // On disk every V12 value is unchanged, the queue gains only an empty revived_version, and the two new tables are empty.
        assertEquals(LATEST_VERSION, userVersion())
        v10Tables.forEach { table ->
            val expected = if (table == "sync_queue") v12.getValue(table).map { it + null } else v12.getValue(table)
            assertEquals(expected, rowsRaw(table), table)
        }
        careTables.forEach { assertEquals(0L, countRows(it), it) }
    }

    @Test
    fun careAddedAfterV13MigrationSurvivesReopeningAndGoesOutAfterTheV12Changes() = runBlocking {
        seedV12()
        val jan12 = kotlinx.datetime.LocalDate(2027, 1, 12).toEpochDays()
        val first = openLatest()
        val closed = assertIs<CareCloseResult.Closed>(fertilizeOnDue(first, 1, jan12, "c-1"))
        assertEquals(jan12 + 30, closed.nextDueEpochDay)
        first.close()

        val v13 = openLatest()
        val care = CareRepository(v13)
        assertEquals(listOf(CareSchedule(1, CareType.FERTILIZING, 30, jan12 + 30)), care.schedules())
        assertEquals(listOf("c-1"), care.historyFor(1).map { it.id })
        assertEquals(listOf("e1"), WateringRepository(v13).historyFor(1).map { it.id }, "watering history is apart")

        // The server has plant 1 and watering record e2 at version 1, as the V12 app last saw them.
        val server = FakeSyncServer(session = "user-a")
        val plant = """{"id": "$plantServerId", "user_id": "user-a", "name": "몬스테라", "location": "거실"}"""
        val event = """{"id": "$eventServerId", "user_id": "user-a", "plant_id": "$plantServerId", "kind": "snoozed", """ +
            """"occurred_at": "2027-01-11T15:00:00Z"}"""
        listOf("plants" to plant, "care_events" to event).forEachIndexed { index, (table, row) ->
            val request = Json.parseToJsonElement("""{"table_name": "$table", "op": "upsert", "base_version": null, "row_data": $row}""")
            assertTrue(assertIs<WriteOutcome.Answered>(server.write("seed-$index", request.jsonObject)).applied)
        }
        val queue = ChangeQueue(v13, server, MemoryPhotoFiles()) { 1799708400000 }
        assertEquals(4, queue.count("user-a"), "the V12 plant change and deletion, the care schedule and its completion")
        assertEquals(0, queue.send("user-a"))
        assertEquals(
            listOf("plants" to "upsert", "care_events" to "delete", "fertilizing_schedules" to "upsert", "care_completions" to "upsert"),
            server.received.drop(2).map { (_, request) ->
                request.getValue("table_name").jsonPrimitive.content to request.getValue("op").jsonPrimitive.content
            },
            "waiting V12 changes first, in the order they were made",
        )
        val schedule = server.rowsOf("fertilizing_schedules").single()
        assertEquals(plantServerId, schedule.getValue("id").jsonPrimitive.content, "a schedule shares its plant's server id")
        assertEquals("2027-02-11", schedule.getValue("next_due_on").jsonPrimitive.content)
        assertEquals("fertilizing", server.rowsOf("care_completions").single().getValue("care_type").jsonPrimitive.content)
        v13.close()
    }

    @Test
    fun missingV12ToV13MigrationFailsWithoutTouchingV12Records() = runBlocking {
        val v12 = seedV12()

        val withoutMigration = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
            )
            .build()
        assertFailsWith<IllegalStateException> { PlantRepository(withoutMigration).getAll() }
        withoutMigration.close()

        assertEquals(12L, userVersion(), "still the V12 file")
        v10Tables.forEach { assertEquals(v12.getValue(it), rowsRaw(it), it) }
    }
}
