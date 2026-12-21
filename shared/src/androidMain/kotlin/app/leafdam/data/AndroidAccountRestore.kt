package app.leafdam.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException

/** More entries than this is no export of this app. */
private const val MAX_RESTORE_ENTRIES = 100_000

/** Largest `data.json` or `manifest.json` read: 64 MiB. */
private const val MAX_RESTORE_JSON_BYTES = 64L * 1024 * 1024

/** A ZIP read once to the end: every entry but the manifest, and the bytes of `manifest.json` and `data.json`. */
private class ReadExport(val entries: List<ExportFile>, val manifest: ByteArray?, val data: ByteArray?)

/** [open], with a source that cannot be opened as null. */
private fun opened(open: () -> InputStream?): InputStream? = try {
    open()
} catch (e: IOException) {
    null
} catch (e: SecurityException) {
    null
}

/** Reads [stream] into memory up to [limit] bytes; null when it holds more. */
private fun readAtMost(stream: InputStream, limit: Long, digest: MessageDigest? = null, keep: ByteArrayOutputStream? = null): Long? {
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) return size
        size += read
        if (size > limit) return null
        digest?.update(buffer, 0, read)
        keep?.write(buffer, 0, read)
    }
}

/**
 * Pass 1: reads the whole ZIP once, hashing each entry as it streams and keeping only the two JSON
 * files. Null when it is no ZIP, a cut-off or corrupt one, or beyond the limits (an entry count, a
 * directory, a JSON file over 64 MiB, any other entry over [MAX_GROWTH_PHOTO_BYTES], a second manifest).
 */
private fun readExport(input: InputStream): ReadExport? = try {
    val zip = ZipInputStream(input)
    val entries = mutableListOf<ExportFile>()
    var manifest: ByteArray? = null
    var data: ByteArray? = null
    var count = 0
    while (true) {
        val entry = zip.nextEntry ?: break
        if (++count > MAX_RESTORE_ENTRIES || entry.isDirectory) return null
        val json = entry.name == EXPORT_MANIFEST_PATH || entry.name == EXPORT_DATA_PATH
        val digest = MessageDigest.getInstance("SHA-256")
        val kept = if (json) ByteArrayOutputStream() else null
        val size = readAtMost(zip, if (json) MAX_RESTORE_JSON_BYTES else MAX_GROWTH_PHOTO_BYTES, digest, kept) ?: return null
        when (entry.name) {
            EXPORT_MANIFEST_PATH -> {
                if (manifest != null) return null
                manifest = kept?.toByteArray()
            }
            else -> {
                entries += ExportFile(entry.name, hexOf(digest.digest()), size)
                if (entry.name == EXPORT_DATA_PATH) data = kept?.toByteArray()
            }
        }
    }
    if (count == 0) null else ReadExport(entries, manifest, data)
} catch (e: IOException) {
    null // ZipException is one: a cut-off or corrupt ZIP
} catch (e: IllegalArgumentException) {
    null
}

/** A photo file to take from the ZIP: its entry as the manifest lists it, and the local id it is stored under. */
private class PlannedPhoto(val file: ExportFile, val localId: String)

/**
 * Pass 2: reads the ZIP again and stores each planned photo's file, checked against the manifest
 * once more, adding each stored local id to [stored]. Null when all are stored; [RestoreRefusal.DAMAGED]
 * when an entry is missing or differs, [RestoreRefusal.FAILED] when the source cannot be read or a
 * file cannot be stored.
 */
private suspend fun storePhotos(open: () -> InputStream?, planned: Map<String, PlannedPhoto>, photos: PhotoFiles, stored: MutableList<String>): RestoreRefusal? = try {
    (opened(open) ?: return RestoreRefusal.FAILED).use { input ->
        val zip = ZipInputStream(input)
        val left = planned.toMutableMap()
        while (left.isNotEmpty()) {
            val entry = zip.nextEntry ?: break
            val photo = left.remove(entry.name) ?: continue
            val bytes = ByteArrayOutputStream()
            readAtMost(zip, photo.file.byteSize, keep = bytes) ?: return RestoreRefusal.DAMAGED
            val read = bytes.toByteArray()
            if (read.size.toLong() != photo.file.byteSize || sha256Hex(read) != photo.file.sha256) return RestoreRefusal.DAMAGED
            if (!photos.store(photo.localId, read)) return RestoreRefusal.FAILED
            stored += photo.localId
        }
        if (left.isEmpty()) null else RestoreRefusal.DAMAGED
    }
} catch (e: IOException) {
    RestoreRefusal.FAILED
} catch (e: IllegalArgumentException) {
    RestoreRefusal.DAMAGED
}

/**
 * Restores [userId]'s export (docs/export-format.md) from the ZIP [open] opens, from its start each
 * time it is called (at most twice; null, IOException or SecurityException: it cannot be opened).
 * The file is verified whole before anything is written: format, version, account, every entry's
 * hash and size, and `data.json`. Then the photo files the device lacks are read once more and
 * stored, checked again, and only then are the rows written ([restoreRows]) in one transaction and
 * queued for the server. Anything refused or failed leaves the database as it was and deletes the
 * photo files this run stored; files no row names after the write are deleted too. The source is
 * only read.
 */
suspend fun restoreAccountExport(database: LeafdamDatabase, photos: PhotoFiles, userId: String, open: () -> InputStream?): RestoreOutcome {
    val read = try {
        (opened(open) ?: return RestoreOutcome.Refused(RestoreRefusal.FAILED)).use { readExport(it) }
    } catch (e: IOException) {
        null // closing a stream that was read whole
    } ?: return RestoreOutcome.Refused(RestoreRefusal.DAMAGED)
    checkExportManifest(read.manifest?.decodeToString(), read.entries, exportAccountHash(userId))?.let { return RestoreOutcome.Refused(it) }
    val listed = read.entries.associateBy { it.path }
    val data = try {
        restoreDataOf(checkNotNull(read.data).decodeToString(), listed.keys)
    } catch (e: Exception) {
        return RestoreOutcome.Refused(RestoreRefusal.DAMAGED)
    }

    val pull = database.pullDao()
    val planned = mutableMapOf<String, PlannedPhoto>()
    for (photo in data.photos) {
        val path = photo.file ?: continue
        if (pull.localIdOf(SyncTable.PHOTOS.stored, photo.id) != null) continue
        planned[path] = PlannedPhoto(listed.getValue(path), if (pull.photo(photo.id) == null) photo.id else newUuid())
    }
    val stored = mutableListOf<String>()
    suspend fun refused(reason: RestoreRefusal): RestoreOutcome {
        stored.forEach { photos.delete(it) }
        return RestoreOutcome.Refused(reason)
    }
    if (planned.isNotEmpty()) storePhotos(open, planned, photos, stored)?.let { return refused(it) }

    val photoLocalIds = data.photos.mapNotNull { photo -> photo.file?.let { planned[it] }?.let { photo.id to it.localId } }.toMap()
    val written = try {
        database.restoreRows(userId, data, photoLocalIds)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return refused(RestoreRefusal.FAILED)
    }
    stored.filter { it !in written.writtenPhotoIds && pull.photo(it) == null }.forEach { photos.delete(it) }
    return written.restored
}
