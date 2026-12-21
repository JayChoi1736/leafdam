package app.leafdam.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.coroutines.cancellation.CancellationException

/** More entries than this is no export of this app. */
private const val MAX_RESTORE_ENTRIES = 100_000

/** Largest `data.json` or `manifest.json` read: 64 MiB. */
private const val MAX_RESTORE_JSON_BYTES = 64L * 1024 * 1024

/** A ZIP read once: every entry but the manifest, and the bytes of `manifest.json` and `data.json`. */
private class ReadExport(val entries: List<ExportFile>, val manifest: ByteArray?, val data: ByteArray?)

/** What [open] opens, copied whole to a new file in [folder]; null when it cannot be opened, read or kept. */
private fun copied(open: () -> InputStream?, folder: File): File? {
    val copy = try {
        File.createTempFile("restore-", ".zip", folder)
    } catch (e: IOException) {
        return null
    }
    val whole = try {
        open()?.use { input -> copy.outputStream().use { input.copyTo(it) } } != null
    } catch (e: IOException) {
        false
    } catch (e: SecurityException) {
        false
    }
    if (!whole) copy.delete()
    return copy.takeIf { whole }
}

/** Reads [stream] to its end, up to [limit] bytes; null when it holds more. */
private fun readAtMost(
    stream: InputStream,
    limit: Long,
    digest: MessageDigest? = null,
    checksum: CRC32? = null,
    keep: ByteArrayOutputStream? = null,
): Long? {
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) return size
        size += read
        if (size > limit) return null
        digest?.update(buffer, 0, read)
        checksum?.update(buffer, 0, read)
        keep?.write(buffer, 0, read)
    }
}

/**
 * Pass 1: reads every entry the ZIP's directory lists, hashing each as it streams and keeping only
 * the two JSON files. Null when an entry cannot be read, differs from the size or CRC-32 the
 * directory gives for it (the only check of the manifest's own bytes), or is beyond the limits (the
 * entry count, a directory, a JSON file over 64 MiB, any other entry over [MAX_GROWTH_PHOTO_BYTES],
 * a second manifest).
 */
private fun readExport(zip: ZipFile): ReadExport? = try {
    if (zip.size() > MAX_RESTORE_ENTRIES) return null
    val entries = mutableListOf<ExportFile>()
    var manifest: ByteArray? = null
    var data: ByteArray? = null
    for (entry in zip.entries()) {
        if (entry.isDirectory) return null
        val json = entry.name == EXPORT_MANIFEST_PATH || entry.name == EXPORT_DATA_PATH
        val digest = MessageDigest.getInstance("SHA-256")
        val checksum = CRC32()
        val kept = if (json) ByteArrayOutputStream() else null
        val limit = if (json) MAX_RESTORE_JSON_BYTES else MAX_GROWTH_PHOTO_BYTES
        val size = zip.getInputStream(entry).use { readAtMost(it, limit, digest, checksum, kept) } ?: return null
        if (size != entry.size || checksum.value != entry.crc) return null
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
    ReadExport(entries, manifest, data)
} catch (e: IOException) {
    null // ZipException is one: an entry that does not read as the directory says
} catch (e: IllegalArgumentException) {
    null
}

/** A photo file to take from the ZIP: its entry as the manifest lists it, and the local id it is stored under. */
private class PlannedPhoto(val file: ExportFile, val localId: String)

/**
 * Pass 2: stores each planned photo's file from the ZIP, checked against the manifest once more,
 * adding each stored local id to [stored]. Null when all are stored; [RestoreRefusal.DAMAGED] when
 * an entry is missing or differs, [RestoreRefusal.FAILED] when the ZIP cannot be read or a file
 * cannot be stored.
 */
private suspend fun storePhotos(zip: ZipFile, planned: Collection<PlannedPhoto>, photos: PhotoFiles, stored: MutableList<String>): RestoreRefusal? = try {
    for (photo in planned) {
        val entry = zip.getEntry(photo.file.path) ?: return RestoreRefusal.DAMAGED
        val bytes = ByteArrayOutputStream()
        zip.getInputStream(entry).use { readAtMost(it, photo.file.byteSize, keep = bytes) } ?: return RestoreRefusal.DAMAGED
        val read = bytes.toByteArray()
        if (read.size.toLong() != photo.file.byteSize || sha256Hex(read) != photo.file.sha256) return RestoreRefusal.DAMAGED
        if (!photos.store(photo.localId, read)) return RestoreRefusal.FAILED
        stored += photo.localId
    }
    null
} catch (e: IOException) {
    RestoreRefusal.FAILED
} catch (e: IllegalArgumentException) {
    RestoreRefusal.DAMAGED
}

/**
 * Restores [userId]'s export (docs/export-format.md) from the ZIP [open] opens (null, IOException or
 * SecurityException: it cannot be opened). The source is read once, into a copy in [scratch] that is
 * deleted before this returns, and the copy is opened as a ZIP file is: by the directory at its end,
 * so a file that is cut off or changed there is refused like any other damage. The file is verified
 * whole before anything else is written: every entry against the directory, then format, version,
 * account, every entry's hash and size, and `data.json`. Then the photo files the device lacks are
 * stored, checked again, and only then are the rows written ([restoreRows]) in one transaction and
 * queued for the server. Anything refused or failed leaves the database as it was and deletes the
 * photo files this run stored; files no row names after the write are deleted too.
 */
suspend fun restoreAccountExport(database: LeafdamDatabase, photos: PhotoFiles, userId: String, scratch: File, open: () -> InputStream?): RestoreOutcome {
    val copy = copied(open, scratch) ?: return RestoreOutcome.Refused(RestoreRefusal.FAILED)
    try {
        val zip = try {
            ZipFile(copy)
        } catch (e: IOException) {
            return RestoreOutcome.Refused(RestoreRefusal.DAMAGED) // ZipException is one: no ZIP, or no whole directory at its end
        } catch (e: IllegalArgumentException) {
            return RestoreOutcome.Refused(RestoreRefusal.DAMAGED)
        }
        return zip.use { restoreZip(database, photos, userId, it) }
    } finally {
        copy.delete()
    }
}

private suspend fun restoreZip(database: LeafdamDatabase, photos: PhotoFiles, userId: String, zip: ZipFile): RestoreOutcome {
    val read = readExport(zip) ?: return RestoreOutcome.Refused(RestoreRefusal.DAMAGED)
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
    storePhotos(zip, planned.values, photos, stored)?.let { return refused(it) }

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
