package app.leafdam.data

import androidx.compose.runtime.Composable
import androidx.room.Dao
import androidx.room.Query
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val EXPORT_FORMAT = "leafdam-export"
const val EXPORT_FORMAT_VERSION = 1
const val EXPORT_MANIFEST_PATH = "manifest.json"
const val EXPORT_DATA_PATH = "data.json"

/** What the account hash is taken over: this prefix, then the user id. */
const val EXPORT_ACCOUNT_HASH_PREFIX = "leafdam-account:"

/** One file of the ZIP as the manifest lists it. */
data class ExportFile(val path: String, val sha256: String, val byteSize: Long)

/** A photo file to copy into the ZIP: [localId] names the file on this device, [path] the ZIP entry. */
internal data class ExportPhoto(val localId: String, val path: String)

/** One account's rows as `data.json`, and the photo files that go with them. */
internal class ExportSnapshot(val data: JsonObject, val photos: List<ExportPhoto>, val plantCount: Int, val missingPhotos: Int)

/** What became of an export. */
sealed interface ExportOutcome {
    data class Saved(val plants: Int, val photos: Int, val missingPhotos: Int) : ExportOutcome

    /** Nothing usable was written; local records are untouched. */
    data object Failed : ExportOutcome
}

private val PHOTO_EXTENSIONS = mapOf(
    "image/jpeg" to ".jpg",
    "image/png" to ".png",
    "image/webp" to ".webp",
    "image/heic" to ".heic",
    "image/heif" to ".heif",
    "image/gif" to ".gif",
)

/** The ZIP path of a photo. */
fun exportPhotoPath(photoId: String, mimeType: String?): String = "photos/$photoId${PHOTO_EXTENSIONS[mimeType].orEmpty()}"

/** `manifest.json`. */
fun exportManifest(accountHash: String, createdAtEpochMillis: Long, files: List<ExportFile>): JsonObject = buildJsonObject {
    put("format", EXPORT_FORMAT)
    put("format_version", EXPORT_FORMAT_VERSION)
    put("account_hash", accountHash)
    put("created_at", serverTime(createdAtEpochMillis))
    put(
        "files",
        buildJsonArray {
            files.forEach { file ->
                add(
                    buildJsonObject {
                        put("path", file.path)
                        put("sha256", file.sha256)
                        put("byte_size", file.byteSize)
                    },
                )
            }
        },
    )
}

/** Suggested file name: `leafdam-export-2027-01-12.zip` for [today]. */
fun exportFileName(today: LocalDate): String = "leafdam-export-$today.zip"

/**
 * Reads one account's rows by explicit owner, whatever partition is shown: guest rows and other
 * accounts' rows never match. Order is fixed so the same rows always give the same `data.json`.
 */
@Dao
internal interface ExportDao {
    @Query("SELECT * FROM plants WHERE user_id = :userId ORDER BY id")
    suspend fun plants(userId: String): List<PlantEntity>

    @Query("SELECT * FROM watering_schedules WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) ORDER BY plant_id")
    suspend fun schedules(userId: String): List<WateringScheduleEntity>

    @Query(
        "SELECT * FROM care_schedules WHERE care_type = :careType " +
            "AND plant_id IN (SELECT id FROM plants WHERE user_id = :userId) ORDER BY plant_id",
    )
    suspend fun careSchedules(userId: String, careType: String): List<CareScheduleEntity>

    @Query(
        "SELECT * FROM watering_events WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "ORDER BY plant_id, occurred_at_epoch_ms, id",
    )
    suspend fun events(userId: String): List<WateringEventEntity>

    @Query(
        "SELECT * FROM care_completions WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "ORDER BY plant_id, occurred_at_epoch_ms, id",
    )
    suspend fun careCompletions(userId: String): List<CareCompletionEntity>

    @Query(
        "SELECT * FROM growth_records WHERE plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "ORDER BY plant_id, created_at_epoch_ms, id",
    )
    suspend fun growthRecords(userId: String): List<GrowthRecordEntity>

    @Query(
        "SELECT growth_photos.* FROM growth_photos JOIN growth_records ON growth_records.id = growth_photos.record_id " +
            "WHERE growth_records.plant_id IN (SELECT id FROM plants WHERE user_id = :userId) " +
            "ORDER BY growth_records.plant_id, growth_photos.added_at_epoch_ms, growth_photos.id",
    )
    suspend fun photos(userId: String): List<GrowthPhotoEntity>
}

/**
 * Reads [userId]'s rows in one write transaction: first `queueNeverSent(userId)` (idempotent; gives
 * every row its server id), then the rows, as the server's columns without `user_id`, keyed by
 * server id (docs/export-format.md). [hasFile] is asked after the transaction, so a slow file
 * check never holds the database.
 */
internal suspend fun LeafdamDatabase.exportSnapshot(userId: String, hasFile: suspend (String) -> Boolean): ExportSnapshot {
    val sync = syncDao()
    val export = exportDao()
    class PhotoRow(val localId: String, val path: String, val row: JsonObject)
    val (tables, photoRows) = write {
        queueNeverSent(userId)
        suspend fun serverId(table: SyncTable, localId: String): String =
            checkNotNull(sync.row(table.stored, localId)) { "${table.stored} $localId has no server id" }.serverId
        suspend fun plantId(localId: Long): String = serverId(SyncTable.PLANTS, localId.toString())
        fun JsonObject.withoutOwner() = JsonObject(this - "user_id")

        val plants = export.plants(userId)
        val tables = linkedMapOf<String, List<JsonObject>>()
        tables[SyncTable.PLANTS.stored] = plants.map { SyncRows.plant(plantId(it.id), userId, it).withoutOwner() }
        tables[SyncTable.SCHEDULES.stored] = export.schedules(userId).map {
            val plant = plantId(it.plantId)
            SyncRows.schedule(plant, userId, plant, it).withoutOwner()
        }
        CareType.entries.forEach { type ->
            tables[type.scheduleTable.stored] = export.careSchedules(userId, type.stored).map {
                val plant = plantId(it.plantId)
                SyncRows.schedule(plant, userId, plant, it.intervalDays, it.nextDueEpochDay).withoutOwner()
            }
        }
        tables[SyncTable.CARE_EVENTS.stored] = export.events(userId).map {
            SyncRows.careEvent(serverId(SyncTable.CARE_EVENTS, it.id), userId, plantId(it.plantId), it, createdBy = null).withoutOwner()
        }
        tables[SyncTable.CARE_COMPLETIONS.stored] = export.careCompletions(userId).map {
            SyncRows.careCompletion(serverId(SyncTable.CARE_COMPLETIONS, it.id), userId, plantId(it.plantId), it).withoutOwner()
        }
        tables[SyncTable.GROWTH_RECORDS.stored] = export.growthRecords(userId).map {
            SyncRows.growthRecord(serverId(SyncTable.GROWTH_RECORDS, it.id), userId, plantId(it.plantId), it).withoutOwner()
        }
        val photoRows = export.photos(userId).map {
            val id = serverId(SyncTable.PHOTOS, it.id)
            val row = SyncRows.photo(id, userId, serverId(SyncTable.GROWTH_RECORDS, it.recordId), it, objectPath = "")
            PhotoRow(it.id, exportPhotoPath(id, it.mimeType), JsonObject(row.filterKeys { key -> key in PHOTO_COLUMNS }))
        }
        tables to photoRows
    }
    val photos = mutableListOf<ExportPhoto>()
    val photoJson = photoRows.map { photo ->
        val present = hasFile(photo.localId)
        if (present) photos += ExportPhoto(photo.localId, photo.path)
        JsonObject(photo.row + ("file" to if (present) JsonPrimitive(photo.path) else JsonNull))
    }
    val data = JsonObject(
        EXPORT_TABLES.associateWith { table ->
            JsonArray(if (table == SyncTable.PHOTOS.stored) photoJson else tables.getValue(table))
        },
    )
    return ExportSnapshot(data, photos, tables.getValue(SyncTable.PLANTS.stored).size, photoRows.size - photos.size)
}

/** The arrays of `data.json`, in the order they are written. */
private val EXPORT_TABLES = listOf(
    SyncTable.PLANTS, SyncTable.SCHEDULES, SyncTable.FERTILIZING_SCHEDULES, SyncTable.REPOTTING_SCHEDULES,
    SyncTable.CARE_EVENTS, SyncTable.CARE_COMPLETIONS, SyncTable.GROWTH_RECORDS, SyncTable.PHOTOS,
).map { it.stored }

/** The server columns of a photo that `data.json` keeps; the upload state and object path are the server's business. */
private val PHOTO_COLUMNS = setOf("id", "record_id", "mime_type", "byte_size", "client_added_at")

/** Saves the signed-in account's records as one ZIP where the user picks (docs/export-format.md). */
interface AccountExports {
    /** Returns a launcher for the system "save as" picker with a suggested file name. [onPicked] gets the target URI, or null when canceled. */
    @Composable
    fun rememberSaver(onPicked: (String?) -> Unit): (String) -> Unit

    /** Writes [userId]'s export to [targetUri]. Never throws for a target that cannot be written. */
    suspend fun write(userId: String, targetUri: String): ExportOutcome

    /** Returns a launcher for the system "open" picker. [onPicked] gets the picked file's URI, or null when canceled. */
    @Composable
    fun rememberOpener(onPicked: (String?) -> Unit): () -> Unit

    /** Restores [userId]'s export from [sourceUri] (docs/export-format.md). Never throws for a source that cannot be read. */
    suspend fun restore(userId: String, sourceUri: String): RestoreOutcome
}
