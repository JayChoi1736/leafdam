package app.leafdam.data

/** Longest memo a growth record keeps, in characters. */
const val MAX_GROWTH_MEMO_LENGTH = 2000

/**
 * Metadata of a photo copied into the app (docs/growth-records.md). The file itself is
 * GrowthPhotos' business; [id] names it. [sourceUri] is where the user picked it from.
 */
data class GrowthPhoto(
    val id: String,
    val sourceUri: String,
    val mimeType: String?,
    val byteSize: Long,
    val addedAtEpochMillis: Long,
)

/** A growth note of plant [plantId] on calendar date [epochDay], with an optional [photo]. */
data class GrowthRecord(
    val id: String,
    val plantId: Long,
    val epochDay: Long,
    val memo: String,
    val photo: GrowthPhoto?,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long? = null,
)

/** Result of [GrowthRepository.save]. */
sealed interface GrowthSaveResult {
    /**
     * Stored. [droppedPhotoId] is the photo the record had before and no longer references
     * (removed or replaced); its file can be deleted now.
     */
    data class Saved(val record: GrowthRecord, val droppedPhotoId: String?) : GrowthSaveResult

    /** The record id is already used by another plant's record. Nothing changed. */
    data object OtherPlant : GrowthSaveResult
}

/**
 * Saves and reads growth records of the active partition's plants from the local store; no
 * remote calls, no image bytes. Every write runs in one transaction and never touches plants,
 * watering history or schedules; an account's record, and its photo added or dropped, also go
 * into its change queue there (docs/photo-storage.md).
 */
class GrowthRepository(private val database: LeafdamDatabase) {
    private val dao = database.growthDao()
    private val plants = database.plantDao()

    /**
     * Creates record [id] of plant [plantId] or, when it exists, replaces its date, memo and
     * photo. Saving the same values again changes nothing but the update time. [photo] null
     * removes a previous photo. Rejects a blank id, a memo longer than [MAX_GROWTH_MEMO_LENGTH]
     * and a record with neither memo nor photo. Fails if the plant is not in the active partition.
     */
    suspend fun save(
        id: String,
        plantId: Long,
        epochDay: Long,
        memo: String,
        photo: GrowthPhoto?,
        nowMillis: Long,
    ): GrowthSaveResult {
        require(id.isNotBlank()) { "Growth record id must not be blank" }
        require(memo.length <= MAX_GROWTH_MEMO_LENGTH) { "Memo longer than $MAX_GROWTH_MEMO_LENGTH" }
        require(memo.isNotBlank() || photo != null) { "A growth record needs a memo or a photo" }
        return database.write {
            checkNotNull(plants.getById(plantId)) { "No plant with id $plantId" }
            val existing = dao.getRecord(id)
            if (existing != null && existing.plantId != plantId) return@write GrowthSaveResult.OtherPlant
            if (existing == null) {
                dao.insertRecord(GrowthRecordEntity(id, plantId, epochDay, memo, nowMillis, null))
            } else {
                check(dao.updateRecord(id, epochDay, memo, nowMillis) == 1)
            }
            val previous = dao.photoForRecord(id)
            val dropped = previous?.takeIf { it.id != photo?.id }
            if (dropped != null) check(dao.deletePhoto(dropped.id) == 1)
            if (photo != null && previous?.id != photo.id) dao.insertPhoto(photo.toEntity(id))
            // The record goes before its photos; a dropped photo's server copy goes before the new one takes its place.
            database.queueChange(SyncTable.GROWTH_RECORDS, plantId, id)
            if (dropped != null && database.syncDao().row(SyncTable.PHOTOS.stored, dropped.id) != null) {
                database.queueChange(SyncTable.PHOTOS, plantId, dropped.id)
            }
            if (photo != null && previous?.id != photo.id) database.queueChange(SyncTable.PHOTOS, plantId, photo.id)
            GrowthSaveResult.Saved(checkNotNull(load(id)), dropped?.id)
        }
    }

    /** Record [id] if it belongs to plant [plantId], else null. */
    suspend fun get(plantId: Long, id: String): GrowthRecord? = load(id)?.takeIf { it.plantId == plantId }

    /** Growth records of [plantId], newest date first, then the later written first. */
    suspend fun recordsFor(plantId: Long): List<GrowthRecord> {
        val photos = dao.photosForPlant(plantId).associateBy { it.recordId }
        return dao.recordsForPlant(plantId).map { it.toRecord(photos[it.id]) }
    }

    /** The picture of each plant that has one: the photo of its newest growth record with a photo. */
    suspend fun covers(): Map<Long, String> = dao.plantPhotosNewestLast().associate { it.plantId to it.photoId }

    private suspend fun load(id: String): GrowthRecord? = dao.getRecord(id)?.let { it.toRecord(dao.photoForRecord(id)) }

    private fun GrowthRecordEntity.toRecord(photo: GrowthPhotoEntity?) = GrowthRecord(
        id, plantId, epochDay, memo,
        photo?.let { GrowthPhoto(it.id, it.sourceUri, it.mimeType, it.byteSize, it.addedAtEpochMillis) },
        createdAtEpochMillis, updatedAtEpochMillis,
    )

    private fun GrowthPhoto.toEntity(recordId: String) =
        GrowthPhotoEntity(id, recordId, sourceUri, mimeType, byteSize, addedAtEpochMillis)
}
