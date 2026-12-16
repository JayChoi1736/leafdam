package app.leafdam.data

import androidx.room.ConstructedBy
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

const val LEAFDAM_DATABASE_FILE = "leafdam.db"

@Entity(tableName = "plants")
internal data class PlantEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
)

@Dao
internal interface PlantDao {
    @Insert
    suspend fun insert(plant: PlantEntity): Long

    @Query("SELECT * FROM plants ORDER BY id")
    suspend fun getAll(): List<PlantEntity>
}

/**
 * Local store. Schema history lives in shared/schemas; bump [version] only together with a
 * Migration and a migration test. No destructive fallback: a missing migration must fail loudly
 * instead of wiping records (docs/local-schema-migration-recovery.md M-4, MF-04).
 */
@Database(entities = [PlantEntity::class], version = 1)
@ConstructedBy(LeafdamDatabaseConstructor::class)
abstract class LeafdamDatabase : RoomDatabase() {
    internal abstract fun plantDao(): PlantDao
}

@Suppress("KotlinNoActualForExpect")
expect object LeafdamDatabaseConstructor : RoomDatabaseConstructor<LeafdamDatabase> {
    override fun initialize(): LeafdamDatabase
}

fun RoomDatabase.Builder<LeafdamDatabase>.buildLeafdamDatabase(): LeafdamDatabase =
    setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
