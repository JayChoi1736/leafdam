package app.leafdam.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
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
 * Test-only V2 of the production schema: same "plants" table plus one optional column, the
 * MIG-01 example in docs/local-schema-migration-recovery.md. The real V2 is not decided yet, so
 * it lives here instead of in the app. When the app gets a real V2, move this test onto it.
 */
@Entity(tableName = "plants")
data class PlantV2Row(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val location: String?,
)

@Dao
interface PlantV2Dao {
    @Query("SELECT * FROM plants ORDER BY id")
    suspend fun getAll(): List<PlantV2Row>
}

@Database(entities = [PlantV2Row::class], version = 2, exportSchema = false)
abstract class LeafdamDatabaseV2Fixture : RoomDatabase() {
    abstract fun plantDao(): PlantV2Dao
}

private val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE plants ADD COLUMN location TEXT")
    }
}

class PlantMigrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("plant-migration-test.db")

    private fun openV1(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    private fun v2Builder(): RoomDatabase.Builder<LeafdamDatabaseV2Fixture> =
        Room.databaseBuilder(context, LeafdamDatabaseV2Fixture::class.java, dbFile.absolutePath)
            .setDriver(BundledSQLiteDriver())

    private fun seedV1(): List<Plant> = runBlocking {
        val v1 = openV1()
        val repository = PlantRepository(v1)
        val saved = listOf(repository.add("몬스테라"), repository.add("스투키 🌵"), repository.add("고무나무"))
        v1.close()
        saved
    }

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun v1PlantsKeepIdAndNameAfterMigratingToV2() = runBlocking {
        val saved = seedV1()

        val v2 = v2Builder().addMigrations(MIGRATION_1_2).build()
        val migrated = v2.plantDao().getAll()
        v2.close()

        assertEquals(saved.map { PlantV2Row(it.id, it.name, location = null) }, migrated)
    }

    @Test
    fun missingMigrationFailsWithoutWipingV1Plants() = runBlocking {
        val saved = seedV1()

        val v2 = v2Builder().build()
        assertFailsWith<IllegalStateException> { v2.plantDao().getAll() }
        v2.close()

        val v1 = openV1()
        assertEquals(saved, PlantRepository(v1).getAll())
        v1.close()
    }
}
