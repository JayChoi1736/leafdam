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

/*
 * Starts from the file an installed V1 app left behind: the createSql and setupQueries of
 * shared/schemas/app.leafdam.data.LeafdamDatabase/1.json, written with the same bundled driver.
 * Opening it with the production builder runs MIGRATION_1_2, and Room then checks the migrated
 * tables against the V2 entities, so a migration that drifts from 2.json fails here too.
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

    private fun openV2(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun v1PlantsKeepIdAndNameAfterMigratingToV2() = runBlocking {
        val saved = seedV1()
        assertEquals(listOf(1L, 3L, 4L), saved.map { it.id })

        val v2 = openV2()
        assertEquals(saved, PlantRepository(v2).getAll())
        saved.forEach { assertEquals(emptyList(), WateringRepository(v2).historyFor(it.id)) }
        v2.close()

        assertEquals(2L, userVersion())
    }

    @Test
    fun migratedPlantsAcceptWateringHistoryThatSurvivesReopening() = runBlocking {
        val monstera = seedV1().first()
        val event = WateringEvent("e1", monstera.id, 1_797_400_000_000)

        val v2 = openV2()
        WateringRepository(v2).record(event)
        v2.close()

        val reopened = openV2()
        assertEquals(listOf(event), WateringRepository(reopened).historyFor(monstera.id))
        reopened.close()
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
