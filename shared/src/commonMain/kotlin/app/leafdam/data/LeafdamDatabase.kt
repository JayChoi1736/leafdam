package app.leafdam.data

import androidx.room.ColumnInfo
import androidx.room.ConstructedBy
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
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
 * One completed watering. [id] is chosen by the caller and stays the same across retries, so
 * saving the same event twice leaves one row. No cascade: a plant with watering history cannot
 * be deleted, because records must not disappear silently (local-schema-migration-recovery M-4).
 */
@Entity(
    tableName = "watering_events",
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
    indices = [Index("plant_id")],
)
internal data class WateringEventEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "completed_at_epoch_ms") val completedAtEpochMillis: Long,
)

@Dao
internal interface WateringEventDao {
    /** Returns the new rowid, or -1 when an event with the same id already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: WateringEventEntity): Long

    @Query("SELECT * FROM watering_events WHERE plant_id = :plantId ORDER BY completed_at_epoch_ms, id")
    suspend fun getForPlant(plantId: Long): List<WateringEventEntity>
}

/** V1 -> V2 adds watering history and leaves plants untouched. SQL copied from schemas/.../2.json. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `watering_events` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                "`completed_at_epoch_ms` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_watering_events_plant_id` ON `watering_events` (`plant_id`)")
    }
}

/**
 * Local store. Schema history lives in shared/schemas; bump [version] only together with a
 * Migration and a migration test. No destructive fallback: a missing migration must fail loudly
 * instead of wiping records (docs/local-schema-migration-recovery.md M-4, MF-04).
 */
@Database(entities = [PlantEntity::class, WateringEventEntity::class], version = 2)
@ConstructedBy(LeafdamDatabaseConstructor::class)
abstract class LeafdamDatabase : RoomDatabase() {
    internal abstract fun plantDao(): PlantDao
    internal abstract fun wateringEventDao(): WateringEventDao
}

@Suppress("KotlinNoActualForExpect")
expect object LeafdamDatabaseConstructor : RoomDatabaseConstructor<LeafdamDatabase> {
    override fun initialize(): LeafdamDatabase
}

fun RoomDatabase.Builder<LeafdamDatabase>.buildLeafdamDatabase(): LeafdamDatabase =
    setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(MIGRATION_1_2)
        .build()
