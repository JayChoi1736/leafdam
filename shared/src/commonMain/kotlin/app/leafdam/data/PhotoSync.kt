package app.leafdam.data

/** The private bucket of growth photos (supabase/migrations, docs/photo-storage.md). */
const val PHOTO_BUCKET = "growth-photos"

/** How long a download link the app asks for stays valid: 5 minutes. The app never stores one. */
const val PHOTO_LINK_SECONDS = 300

/** Cache lifetime stored with every uploaded photo: short, so caches drop it soon after a delete. */
const val PHOTO_CACHE_CONTROL = "max-age=60"

/**
 * Where a photo's object lives: `<owner>/<server photo id>`. The same key on every try and every
 * device, so one photo is at most one object, and the server checks the metadata points there.
 */
internal fun photoObjectPath(userId: String, serverPhotoId: String) = "$userId/$serverPhotoId"

/** Why the server keeps refusing a photo. Such a photo is not tried again until the user asks. */
enum class PhotoRefusal(internal val stored: String) {
    /** Over the bucket's 20 MiB. */
    TOO_LARGE("too_large"),

    /** Not an image type the bucket takes. */
    NOT_AN_IMAGE("not_an_image"),

    /** This device no longer has the photo's file, so there is nothing to upload. */
    FILE_MISSING("file_missing"),
    ;

    internal companion object {
        fun of(stored: String?): PhotoRefusal? = entries.firstOrNull { it.stored == stored }
    }
}

/** What became of one photo upload. */
sealed interface PhotoUpload {
    /** The object is on the server: uploaded now, or already there from an earlier try of the same photo. */
    data object Stored : PhotoUpload

    /** Refused for a reason another try will not change. */
    data class Refused(val reason: PhotoRefusal) : PhotoUpload

    /** No answer, or an error that may pass (session, server): try again later. */
    data object Failed : PhotoUpload
}

/**
 * Where a photo stands between this device and the server, shown next to it apart from the
 * record's own sync line (P-4): [state] of its queued change, and for [SyncState.REJECTED] why.
 */
data class PhotoSyncStatus(val state: SyncState, val refusal: PhotoRefusal? = null)
