package app.leafdam.data

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap

/** Outcome of copying a picked photo into the app ([GrowthPhotos.stage]). */
sealed interface PhotoPick {
    /** Copied to staging; attach [photo] to the form. */
    data class Staged(val photo: GrowthPhoto) : PhotoPick

    /** The app may not read the picked item (access revoked or never granted). */
    data object Denied : PhotoPick

    /** The item is gone, could not be read or is not a whole picture. */
    data object Unreadable : PhotoPick

    /** Bigger than the copy limit. */
    data object TooLarge : PhotoPick
}

/** Photo files of growth records as the change queue reads and writes them (docs/photo-storage.md). */
interface PhotoFiles {
    /** The kept file of [photoId], or null when it is missing. */
    suspend fun read(photoId: String): ByteArray?

    /** Whether the kept file of [photoId] exists. */
    suspend fun has(photoId: String): Boolean

    /** Keeps [bytes] as the file of [photoId], written whole or not at all. True when the file exists afterwards. */
    suspend fun store(photoId: String, bytes: ByteArray): Boolean

    /**
     * Deletes the kept file of [photoId]. True when no kept file is left (deleted now, or already
     * missing); false when storage refused and the file is still there. Call only for a photo whose
     * record is gone or about to go.
     */
    suspend fun delete(photoId: String): Boolean
}

/**
 * Photo files of growth records, kept on this device (docs/growth-records.md). The picked
 * item is read once, when picked, and copied byte for byte into staging; saving the record
 * moves the copy into the app's private files. The database holds only metadata and the photo
 * id that names the file. No URI permission is kept, so revoking access or deleting the
 * original later does not touch saved photos. An account's photos also go to the server and
 * come back from it on another device ([PhotoFiles], docs/photo-storage.md).
 */
interface GrowthPhotos : PhotoFiles {
    /** Returns a launcher for the system photo picker. [onPicked] gets the picked URI, or null when canceled. */
    @Composable
    fun rememberPicker(onPicked: (String?) -> Unit): () -> Unit

    /** Copies [sourceUri] into staging as photo [photoId], if it is a photo that can be shown. Never throws for an unreadable source. */
    suspend fun stage(sourceUri: String, photoId: String, nowMillis: Long): PhotoPick

    /** Moves staged [photoId] into kept files. True when the kept file exists afterwards; safe to repeat. */
    suspend fun keep(photoId: String): Boolean

    /** Deletes the staged copy of [photoId], if any. Kept files are untouched. */
    suspend fun discardStaged(photoId: String)

    /**
     * The image of [photoId] (kept, else staged) the way up it was taken, or null when the file is
     * missing or not an image. Its longer side is less than twice [maxSide] px, unless the photo
     * itself is smaller. Read and decoded off the main thread.
     */
    suspend fun load(photoId: String, maxSide: Int = 1024): ImageBitmap?

    /** What [load] gave lately for the same arguments, if it is still in memory; reads no file. */
    fun recent(photoId: String, maxSide: Int): ImageBitmap?
}
