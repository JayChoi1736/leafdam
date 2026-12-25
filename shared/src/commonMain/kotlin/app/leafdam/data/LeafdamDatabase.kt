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
import androidx.room.Upsert
import androidx.room.immediateTransaction
import androidx.room.migration.Migration
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow

const val LEAFDAM_DATABASE_FILE = "leafdam.db"

/** The account whose records every query reads; NULL (or no row) means records made without an account (V9). */
internal const val ACTIVE_USER = "(SELECT user_id FROM active_account WHERE slot = 0)"

/** Plants of the active partition (docs/account-partition.md). Every read and write of a plant's records goes through it. */
internal const val VISIBLE_PLANT_IDS = "SELECT id FROM plants WHERE user_id IS $ACTIVE_USER"

/**
 * [location] (V6) is where the plant stands, free text; null when not given. [userId] (V9) is the
 * account the plant and every record under it belong to, null for records made without an
 * account (docs/account-partition.md).
 */
@Entity(tableName = "plants")
internal data class PlantEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val location: String? = null,
    @ColumnInfo(name = "user_id") val userId: String? = null,
)

/** Every query reads only the active partition: another account's plant is as good as missing. */
@Dao
internal interface PlantDao {
    @Insert
    suspend fun insert(plant: PlantEntity): Long

    /** Returns the number of rows changed: 0 when no plant of the active partition has [id]. */
    @Query("UPDATE plants SET name = :name, location = :location WHERE id = :id AND user_id IS $ACTIVE_USER")
    suspend fun update(id: Long, name: String, location: String?): Int

    @Query("SELECT * FROM plants WHERE id = :id AND user_id IS $ACTIVE_USER")
    suspend fun getById(id: Long): PlantEntity?

    @Query("SELECT * FROM plants WHERE user_id IS $ACTIVE_USER ORDER BY id")
    suspend fun getAll(): List<PlantEntity>
}

/**
 * Whose records the app shows (V9): one row, [slot] 0. [userId] null means records made without
 * an account. No row reads the same as a null [userId], so a new install starts there.
 */
@Entity(tableName = "active_account")
internal data class ActiveAccountEntity(
    @PrimaryKey val slot: Int = 0,
    @ColumnInfo(name = "user_id") val userId: String?,
)

@Dao
internal interface PartitionDao {
    @Query("SELECT * FROM active_account WHERE slot = 0")
    suspend fun active(): ActiveAccountEntity?

    @Query("SELECT * FROM active_account WHERE slot = 0")
    fun observeActive(): Flow<ActiveAccountEntity?>

    @Upsert
    suspend fun setActive(active: ActiveAccountEntity)

    /** Gives every plant made without an account, with the records under it, to [userId]. Returns how many plants moved. */
    @Query("UPDATE plants SET user_id = :userId WHERE user_id IS NULL")
    suspend fun adoptGuestPlants(userId: String): Int

    // Removing an account the server deleted (AccountPartitions.removeAccount): children before parents.

    @Query(
        "SELECT id FROM growth_photos WHERE record_id IN " +
            "(SELECT id FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)) " +
            "UNION SELECT local_id FROM sync_queue WHERE user_id = :userId AND table_name = 'growth_photos'",
    )
    suspend fun photoIdsOf(userId: String): List<String>

    /** Server ids of the account's rows, and of rows only its waiting changes still name. */
    @Query(
        "DELETE FROM sync_rows WHERE " +
            "(table_name IN ('plants', 'watering_schedules', 'fertilizing_schedules', 'repotting_schedules') " +
            "AND local_id IN (SELECT CAST(id AS TEXT) FROM plants WHERE user_id = :userId)) " +
            "OR (table_name = 'care_events' AND local_id IN " +
            "(SELECT id FROM watering_events WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId))) " +
            "OR (table_name = 'care_completions' AND local_id IN " +
            "(SELECT id FROM care_completions WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId))) " +
            "OR (table_name = 'growth_records' AND local_id IN " +
            "(SELECT id FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId))) " +
            "OR (table_name = 'growth_photos' AND local_id IN (SELECT id FROM growth_photos WHERE record_id IN " +
            "(SELECT id FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)))) " +
            "OR EXISTS (SELECT 1 FROM sync_queue q WHERE q.user_id = :userId " +
            "AND q.table_name = sync_rows.table_name AND q.local_id = sync_rows.local_id)",
    )
    suspend fun forgetServerIdsOf(userId: String)

    @Query("DELETE FROM sync_queue WHERE user_id = :userId")
    suspend fun deleteChangesOf(userId: String)

    @Query(
        "DELETE FROM growth_photos WHERE record_id IN " +
            "(SELECT id FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId))",
    )
    suspend fun deletePhotosOf(userId: String)

    @Query("DELETE FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)")
    suspend fun deleteGrowthRecordsOf(userId: String)

    @Query("DELETE FROM watering_events WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)")
    suspend fun deleteEventsOf(userId: String)

    @Query("DELETE FROM watering_schedules WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)")
    suspend fun deleteSchedulesOf(userId: String)

    @Query("DELETE FROM care_completions WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)")
    suspend fun deleteCareCompletionsOf(userId: String)

    @Query("DELETE FROM care_schedules WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId)")
    suspend fun deleteCareSchedulesOf(userId: String)

    @Query("DELETE FROM plants WHERE user_id = :userId")
    suspend fun deletePlantsOf(userId: String)
}

/**
 * One watering decision: completed, snoozed or skipped ([kind] holds [WateringEventKind.stored]).
 * [id] is chosen by the caller and stays the same across retries, so saving the same event twice
 * leaves one row. No cascade: a plant with watering history cannot be deleted, because records
 * must not disappear silently (local-schema-migration-recovery M-4). New columns go last so a
 * fresh table has the same layout as a migrated one.
 *
 * [recordedEpochDay] and [recordedZoneId] (V5, WD-2) are the device's local date and zone at the
 * moment of recording. Both are null exactly for rows recorded before V5, whose zone is unknown.
 *
 * V7 (docs/watering-actions.md): [closedDueEpochDay] is the due date of the watering this event
 * closed and [dueAfterEpochDay] the schedule's due date it set; both null for rows recorded
 * before V7 or through WateringRepository.record, which can therefore not be corrected or
 * canceled. [canceledAtEpochMillis] and [correctedAtEpochMillis] are when the user canceled the
 * event or changed its kind; a canceled row stays in history.
 */
@Entity(
    tableName = "watering_events",
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
    indices = [Index("plant_id")],
)
internal data class WateringEventEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "occurred_at_epoch_ms") val occurredAtEpochMillis: Long,
    @ColumnInfo(name = "kind", defaultValue = "'completed'") val kind: String,
    @ColumnInfo(name = "recorded_epoch_day") val recordedEpochDay: Long?,
    @ColumnInfo(name = "recorded_zone_id") val recordedZoneId: String?,
    @ColumnInfo(name = "closed_due_epoch_day") val closedDueEpochDay: Long? = null,
    @ColumnInfo(name = "due_after_epoch_day") val dueAfterEpochDay: Long? = null,
    @ColumnInfo(name = "canceled_at_epoch_ms") val canceledAtEpochMillis: Long? = null,
    @ColumnInfo(name = "corrected_at_epoch_ms") val correctedAtEpochMillis: Long? = null,
)

/** Reads only events of the active partition's plants; the updates run after such a read in the same transaction. */
@Dao
internal interface WateringEventDao {
    /** Returns the new rowid, or -1 when an event with the same id already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: WateringEventEntity): Long

    @Query(
        "SELECT * FROM watering_events WHERE plant_id = :plantId AND plant_id IN ($VISIBLE_PLANT_IDS) " +
            "ORDER BY occurred_at_epoch_ms, id",
    )
    suspend fun getForPlant(plantId: Long): List<WateringEventEntity>

    @Query("SELECT * FROM watering_events WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun getById(id: String): WateringEventEntity?

    /** The plant's most recent event that is not canceled, by the same order as [getForPlant]. */
    @Query(
        "SELECT * FROM watering_events WHERE plant_id = :plantId AND plant_id IN ($VISIBLE_PLANT_IDS) " +
            "AND canceled_at_epoch_ms IS NULL ORDER BY occurred_at_epoch_ms DESC, id DESC LIMIT 1",
    )
    suspend fun latestActiveForPlant(plantId: Long): WateringEventEntity?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM watering_events WHERE recorded_epoch_day = :epochDay " +
            "AND canceled_at_epoch_ms IS NULL AND plant_id IN ($VISIBLE_PLANT_IDS))",
    )
    suspend fun hasActiveOn(epochDay: Long): Boolean

    @Query(
        "UPDATE watering_events SET canceled_at_epoch_ms = :at " +
            "WHERE id = :id AND canceled_at_epoch_ms IS NULL AND plant_id IN ($VISIBLE_PLANT_IDS)",
    )
    suspend fun cancel(id: String, at: Long): Int

    @Query(
        "UPDATE watering_events SET kind = :kind, due_after_epoch_day = :dueAfter, corrected_at_epoch_ms = :at " +
            "WHERE id = :id AND canceled_at_epoch_ms IS NULL AND plant_id IN ($VISIBLE_PLANT_IDS)",
    )
    suspend fun correct(id: String, kind: String, dueAfter: Long, at: Long): Int

    @Query("DELETE FROM watering_events WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun delete(id: String): Int
}

/**
 * The watering plan of one plant: water every [intervalDays] days, next on [nextDueEpochDay]
 * (days since 1970-01-01, a calendar date with no time zone). At most one per plant. Computing
 * the next date is the caller's job. No cascade, for the same reason as [WateringEventEntity].
 */
@Entity(
    tableName = "watering_schedules",
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
)
internal data class WateringScheduleEntity(
    @PrimaryKey @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "interval_days") val intervalDays: Int,
    @ColumnInfo(name = "next_due_epoch_day") val nextDueEpochDay: Long,
)

/** Reads only the active partition's schedules. */
@Dao
internal interface WateringScheduleDao {
    @Upsert
    suspend fun upsert(schedule: WateringScheduleEntity)

    @Query("SELECT * FROM watering_schedules WHERE plant_id = :plantId AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun getForPlant(plantId: Long): WateringScheduleEntity?

    @Query("SELECT * FROM watering_schedules WHERE plant_id IN ($VISIBLE_PLANT_IDS) ORDER BY plant_id")
    suspend fun getAll(): List<WateringScheduleEntity>
}

/**
 * One growth note of a plant (V8, docs/growth-records.md): the calendar date the user chose
 * ([epochDay], days since 1970-01-01, no zone) and a [memo] that is blank only when a photo is
 * attached. [id] is made on the device when the form opens, so saving the same form twice
 * leaves one row. No cascade, for the same reason as [WateringEventEntity].
 */
@Entity(
    tableName = "growth_records",
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
    indices = [Index("plant_id")],
)
internal data class GrowthRecordEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "epoch_day") val epochDay: Long,
    val memo: String,
    @ColumnInfo(name = "created_at_epoch_ms") val createdAtEpochMillis: Long,
    @ColumnInfo(name = "updated_at_epoch_ms") val updatedAtEpochMillis: Long?,
)

/**
 * Metadata of the photo attached to a growth record, at most one per record (V8). The image
 * bytes are never stored here: they are a copy in the app's private files named by [id]
 * (GrowthPhotos). [sourceUri] is the Photo Picker URI the copy was made from, kept only to say
 * where it came from; the app never reads it again.
 */
@Entity(
    tableName = "growth_photos",
    foreignKeys = [ForeignKey(entity = GrowthRecordEntity::class, parentColumns = ["id"], childColumns = ["record_id"])],
    indices = [Index("record_id", unique = true)],
)
internal data class GrowthPhotoEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "record_id") val recordId: String,
    @ColumnInfo(name = "source_uri") val sourceUri: String,
    @ColumnInfo(name = "mime_type") val mimeType: String?,
    @ColumnInfo(name = "byte_size") val byteSize: Long,
    @ColumnInfo(name = "added_at_epoch_ms") val addedAtEpochMillis: Long,
)

/**
 * A fertilizing or repotting plan of one plant (V13, docs/care-schedules.md): [careType] holds
 * [CareType.stored], at most one per plant and type, otherwise like [WateringScheduleEntity].
 */
@Entity(
    tableName = "care_schedules",
    primaryKeys = ["plant_id", "care_type"],
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
)
internal data class CareScheduleEntity(
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "care_type") val careType: String,
    @ColumnInfo(name = "interval_days") val intervalDays: Int,
    @ColumnInfo(name = "next_due_epoch_day") val nextDueEpochDay: Long,
)

/**
 * A fertilizing or repotting the user marked done (V13): when ([occurredAtEpochMillis]), the
 * device's date and zone at that moment (WD-2), the due date it closed and the one it set.
 * [canceledAtEpochMillis] is set when the user took it back; the row stays in history. No cascade,
 * for the same reason as [WateringEventEntity].
 */
@Entity(
    tableName = "care_completions",
    foreignKeys = [ForeignKey(entity = PlantEntity::class, parentColumns = ["id"], childColumns = ["plant_id"])],
    indices = [Index("plant_id")],
)
internal data class CareCompletionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "plant_id") val plantId: Long,
    @ColumnInfo(name = "care_type") val careType: String,
    @ColumnInfo(name = "occurred_at_epoch_ms") val occurredAtEpochMillis: Long,
    @ColumnInfo(name = "recorded_epoch_day") val recordedEpochDay: Long,
    @ColumnInfo(name = "recorded_zone_id") val recordedZoneId: String,
    @ColumnInfo(name = "closed_due_epoch_day") val closedDueEpochDay: Long,
    @ColumnInfo(name = "due_after_epoch_day") val dueAfterEpochDay: Long,
    @ColumnInfo(name = "canceled_at_epoch_ms") val canceledAtEpochMillis: Long? = null,
)

/** Reads only the active partition's care schedules and completions; writes follow such a read in one transaction. */
@Dao
internal interface CareDao {
    @Upsert
    suspend fun upsertSchedule(schedule: CareScheduleEntity)

    @Query("SELECT * FROM care_schedules WHERE plant_id = :plantId AND care_type = :careType AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun schedule(plantId: Long, careType: String): CareScheduleEntity?

    @Query("SELECT * FROM care_schedules WHERE plant_id IN ($VISIBLE_PLANT_IDS) ORDER BY plant_id, care_type")
    suspend fun schedules(): List<CareScheduleEntity>

    /** Returns the new rowid, or -1 when a completion with the same id already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCompletion(completion: CareCompletionEntity): Long

    @Query("SELECT * FROM care_completions WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun completion(id: String): CareCompletionEntity?

    @Query(
        "SELECT * FROM care_completions WHERE plant_id = :plantId AND plant_id IN ($VISIBLE_PLANT_IDS) " +
            "ORDER BY occurred_at_epoch_ms, id",
    )
    suspend fun completionsOf(plantId: Long): List<CareCompletionEntity>

    /** The plant's most recent completion of [careType] that is not canceled. */
    @Query(
        "SELECT * FROM care_completions WHERE plant_id = :plantId AND care_type = :careType AND plant_id IN ($VISIBLE_PLANT_IDS) " +
            "AND canceled_at_epoch_ms IS NULL ORDER BY occurred_at_epoch_ms DESC, id DESC LIMIT 1",
    )
    suspend fun latestActive(plantId: Long, careType: String): CareCompletionEntity?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM care_completions WHERE recorded_epoch_day = :epochDay " +
            "AND canceled_at_epoch_ms IS NULL AND plant_id IN ($VISIBLE_PLANT_IDS))",
    )
    suspend fun hasActiveOn(epochDay: Long): Boolean

    @Query(
        "UPDATE care_completions SET canceled_at_epoch_ms = :at " +
            "WHERE id = :id AND canceled_at_epoch_ms IS NULL AND plant_id IN ($VISIBLE_PLANT_IDS)",
    )
    suspend fun cancel(id: String, at: Long): Int

    @Query("DELETE FROM care_completions WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun deleteCompletion(id: String): Int
}

internal data class PlantPhoto(val plantId: Long, val photoId: String)

/** Reads only growth records of the active partition's plants; photo writes follow such a read in one transaction. */
@Dao
internal interface GrowthDao {
    @Insert
    suspend fun insertRecord(record: GrowthRecordEntity)

    @Query(
        "UPDATE growth_records SET epoch_day = :epochDay, memo = :memo, updated_at_epoch_ms = :at " +
            "WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)",
    )
    suspend fun updateRecord(id: String, epochDay: Long, memo: String, at: Long): Int

    @Query("SELECT * FROM growth_records WHERE id = :id AND plant_id IN ($VISIBLE_PLANT_IDS)")
    suspend fun getRecord(id: String): GrowthRecordEntity?

    /** Newest date first; on the same date the later written first. */
    @Query(
        "SELECT * FROM growth_records WHERE plant_id = :plantId AND plant_id IN ($VISIBLE_PLANT_IDS) " +
            "ORDER BY epoch_day DESC, created_at_epoch_ms DESC, id DESC",
    )
    suspend fun recordsForPlant(plantId: Long): List<GrowthRecordEntity>

    @Insert
    suspend fun insertPhoto(photo: GrowthPhotoEntity)

    @Query(
        "SELECT * FROM growth_photos WHERE record_id = :recordId " +
            "AND record_id IN (SELECT id FROM growth_records WHERE plant_id IN ($VISIBLE_PLANT_IDS))",
    )
    suspend fun photoForRecord(recordId: String): GrowthPhotoEntity?

    @Query(
        "SELECT growth_photos.* FROM growth_photos JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE growth_records.plant_id = :plantId AND growth_records.plant_id IN ($VISIBLE_PLANT_IDS)",
    )
    suspend fun photosForPlant(plantId: Long): List<GrowthPhotoEntity>

    @Query(
        "DELETE FROM growth_photos WHERE id = :id " +
            "AND record_id IN (SELECT id FROM growth_records WHERE plant_id IN ($VISIBLE_PLANT_IDS))",
    )
    suspend fun deletePhoto(id: String): Int

    /** Every photo with its plant, the one [recordsForPlant] lists first for a plant coming last. */
    @Query(
        "SELECT growth_records.plant_id AS plantId, growth_photos.id AS photoId " +
            "FROM growth_photos JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE growth_records.plant_id IN ($VISIBLE_PLANT_IDS) " +
            "ORDER BY growth_records.epoch_day, growth_records.created_at_epoch_ms, growth_records.id",
    )
    suspend fun plantPhotosNewestLast(): List<PlantPhoto>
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

/** V2 -> V3 adds watering schedules and leaves plants and history untouched. SQL copied from schemas/.../3.json. */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `watering_schedules` (`plant_id` INTEGER NOT NULL, `interval_days` INTEGER NOT NULL, " +
                "`next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`), " +
                "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
        )
    }
}

/**
 * V3 -> V4 lets watering history hold snoozes and skips. Every existing row was a completion, so
 * it becomes kind 'completed'; its time column is renamed, values untouched. Result matches
 * schemas/.../4.json.
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `watering_events` RENAME COLUMN `completed_at_epoch_ms` TO `occurred_at_epoch_ms`")
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'completed'")
    }
}

/**
 * V4 -> V5 adds the recorded date (WD-2). Old rows kept only the instant, and the zone they were
 * recorded in cannot be recovered from it, so both new columns stay NULL for them (legacy, date
 * not fixed) instead of a guessed value. Existing values are untouched. Result matches
 * schemas/.../5.json.
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `recorded_epoch_day` INTEGER")
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `recorded_zone_id` TEXT")
    }
}

/**
 * V5 -> V6 adds the plant's location. Existing plants get NULL (no location given), names and
 * ids untouched. Result matches schemas/.../6.json.
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `plants` ADD COLUMN `location` TEXT")
    }
}

/**
 * V6 -> V7 links watering events to the watering they closed so the latest one can be corrected
 * or canceled (docs/watering-actions.md). Which due date an old row closed was never stored and
 * is not guessed: the four new columns stay NULL, so those rows show as before and cannot be
 * edited. Existing values are untouched. Result matches schemas/.../7.json.
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `closed_due_epoch_day` INTEGER")
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `due_after_epoch_day` INTEGER")
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `canceled_at_epoch_ms` INTEGER")
        connection.execSQL("ALTER TABLE `watering_events` ADD COLUMN `corrected_at_epoch_ms` INTEGER")
    }
}

/**
 * V7 -> V8 adds growth records and their photo metadata (docs/growth-records.md). Existing
 * tables are untouched. SQL copied from schemas/.../8.json.
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(connection: SQLiteConnection) {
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
    }
}

/**
 * V8 -> V9 splits local records by account (docs/account-partition.md). Every existing plant was
 * made before accounts split anything, so it gets no account (user_id NULL) and the first account
 * to sign in takes it over (AB-1). Nothing else changes; a new, empty active_account table means
 * no account is active. Result matches schemas/.../9.json.
 */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `plants` ADD COLUMN `user_id` TEXT")
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `active_account` (`slot` INTEGER NOT NULL, `user_id` TEXT, PRIMARY KEY(`slot`))",
        )
    }
}

/**
 * V9 -> V10 adds the change queue (docs/sync-push.md): server ids and versions of local rows, and
 * the changes waiting for the server. Both start empty and no existing row changes; an account's
 * records go into the queue when it signs in (AccountPartitions.signedIn). SQL copied from
 * schemas/.../10.json.
 */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(connection: SQLiteConnection) {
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
    }
}

/**
 * V10 -> V11 lets a queued change delete its row on the server (docs/sync-conflicts.md, CF-4):
 * `sync_queue.op`. Every change queued before was a write of the row as it is, so it becomes
 * `upsert`; no other value changes. SQL matches schemas/.../11.json.
 */
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `sync_queue` ADD COLUMN `op` TEXT NOT NULL DEFAULT 'upsert'")
    }
}

/**
 * V11 -> V12 keeps where the server says a photo's object is (docs/photo-storage.md):
 * `sync_rows.object_path`. A photo recorded on the server before its photo storage migration may
 * have its object at another name than `<user_id>/<photo id>`. Rows known before stay null and mean
 * `<user_id>/<photo id>`; no other value changes. SQL matches schemas/.../12.json.
 */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `sync_rows` ADD COLUMN `object_path` TEXT")
    }
}

/**
 * V12 -> V13 adds fertilizing and repotting schedules and their completions
 * (docs/care-schedules.md). Both start empty and no existing table changes. SQL copied from
 * schemas/.../13.json.
 */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `care_schedules` (`plant_id` INTEGER NOT NULL, `care_type` TEXT NOT NULL, " +
                "`interval_days` INTEGER NOT NULL, `next_due_epoch_day` INTEGER NOT NULL, PRIMARY KEY(`plant_id`, `care_type`), " +
                "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `care_completions` (`id` TEXT NOT NULL, `plant_id` INTEGER NOT NULL, " +
                "`care_type` TEXT NOT NULL, `occurred_at_epoch_ms` INTEGER NOT NULL, `recorded_epoch_day` INTEGER NOT NULL, " +
                "`recorded_zone_id` TEXT NOT NULL, `closed_due_epoch_day` INTEGER NOT NULL, `due_after_epoch_day` INTEGER NOT NULL, " +
                "`canceled_at_epoch_ms` INTEGER, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`plant_id`) REFERENCES `plants`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_care_completions_plant_id` ON `care_completions` (`plant_id`)")
    }
}

/**
 * Local store. Schema history lives in shared/schemas; bump [version] only together with a
 * Migration and a migration test. No destructive fallback: a missing migration must fail loudly
 * instead of wiping records (docs/local-schema-migration-recovery.md M-4, MF-04).
 */
@Database(
    entities = [
        PlantEntity::class, WateringEventEntity::class, WateringScheduleEntity::class,
        GrowthRecordEntity::class, GrowthPhotoEntity::class, ActiveAccountEntity::class,
        SyncRowEntity::class, SyncQueueEntity::class, CareScheduleEntity::class, CareCompletionEntity::class,
    ],
    version = 13,
)
@ConstructedBy(LeafdamDatabaseConstructor::class)
abstract class LeafdamDatabase : RoomDatabase() {
    internal abstract fun plantDao(): PlantDao
    internal abstract fun wateringEventDao(): WateringEventDao
    internal abstract fun wateringScheduleDao(): WateringScheduleDao
    internal abstract fun growthDao(): GrowthDao
    internal abstract fun careDao(): CareDao
    internal abstract fun partitionDao(): PartitionDao
    internal abstract fun syncDao(): SyncDao
    internal abstract fun pullDao(): PullDao
    internal abstract fun exportDao(): ExportDao
}

/** Runs [block] in one write transaction; DAO calls inside it use that transaction. */
internal suspend fun <T> LeafdamDatabase.write(block: suspend () -> T): T =
    useWriterConnection { connection -> connection.immediateTransaction { block() } }

@Suppress("KotlinNoActualForExpect")
expect object LeafdamDatabaseConstructor : RoomDatabaseConstructor<LeafdamDatabase> {
    override fun initialize(): LeafdamDatabase
}

fun RoomDatabase.Builder<LeafdamDatabase>.buildLeafdamDatabase(): LeafdamDatabase =
    setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13,
        )
        .build()
