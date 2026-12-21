package app.leafdam.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val exportJson = Json { prettyPrint = true }

/** Lowercase hex of [bytes]. */
internal fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Lowercase hex SHA-256. */
fun sha256Hex(bytes: ByteArray): String = hexOf(MessageDigest.getInstance("SHA-256").digest(bytes))

/** The manifest's `account_hash` for [userId]. */
fun exportAccountHash(userId: String): String = sha256Hex("$EXPORT_ACCOUNT_HASH_PREFIX$userId".encodeToByteArray())

/**
 * Writes [userId]'s export as a ZIP to [out] and closes it (docs/export-format.md): `data.json`,
 * the photo files this device has, then `manifest.json` with every other entry's hash. Photos are
 * read one at a time. Every entry gets the time [nowMillis], so the bytes depend only on the
 * records, the files and the clock. Any IOException (or a photo file that vanished after the
 * snapshot) gives Failed.
 */
suspend fun writeAccountExport(database: LeafdamDatabase, photos: PhotoFiles, userId: String, nowMillis: Long, out: OutputStream): ExportOutcome =
    try {
        out.use {
            val snapshot = database.exportSnapshot(userId) { photos.has(it) }
            ZipOutputStream(out).use { zip ->
                val files = mutableListOf<ExportFile>()
                fun entry(path: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(path).apply { time = nowMillis })
                    zip.write(bytes)
                    zip.closeEntry()
                }
                val data = exportJson.encodeToString(JsonObject.serializer(), snapshot.data).encodeToByteArray()
                entry(EXPORT_DATA_PATH, data)
                files += ExportFile(EXPORT_DATA_PATH, sha256Hex(data), data.size.toLong())
                for (photo in snapshot.photos) {
                    val bytes = photos.read(photo.localId) ?: return@use ExportOutcome.Failed
                    entry(photo.path, bytes)
                    files += ExportFile(photo.path, sha256Hex(bytes), bytes.size.toLong())
                }
                val manifest = exportManifest(exportAccountHash(userId), nowMillis, files)
                entry(EXPORT_MANIFEST_PATH, exportJson.encodeToString(JsonObject.serializer(), manifest).encodeToByteArray())
                ExportOutcome.Saved(snapshot.plantCount, snapshot.photos.size, snapshot.missingPhotos)
            }
        }
    } catch (e: IOException) {
        ExportOutcome.Failed
    }

/**
 * [AccountExports] on Android: the system "save as" picker (Storage Access Framework) gives a
 * document the app may write once; nothing else of the device is touched and nothing is sent.
 */
class AndroidAccountExports(
    context: Context,
    private val database: LeafdamDatabase,
    private val photos: PhotoFiles,
    private val nowMillis: () -> Long,
) : AccountExports {
    private val resolver = context.applicationContext.contentResolver
    private val cacheDir = context.applicationContext.cacheDir

    @Composable
    override fun rememberSaver(onPicked: (String?) -> Unit): (String) -> Unit {
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            onPicked(uri?.toString())
        }
        return { name -> launcher.launch(name) }
    }

    /**
     * Leaving the screen does not stop a write that started, so the picked file is never left cut off.
     * A target that could not be written whole is deleted again, best effort.
     */
    override suspend fun write(userId: String, targetUri: String): ExportOutcome = withContext(Dispatchers.IO + NonCancellable) {
        val uri = Uri.parse(targetUri)
        val outcome = try {
            val out = resolver.openOutputStream(uri, "wt")
            if (out == null) ExportOutcome.Failed else writeAccountExport(database, photos, userId, nowMillis(), out)
        } catch (e: SecurityException) {
            ExportOutcome.Failed
        } catch (e: IOException) {
            ExportOutcome.Failed
        } catch (e: IllegalArgumentException) {
            ExportOutcome.Failed
        }
        if (outcome == ExportOutcome.Failed) {
            try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (e: Exception) {
                // The picker's provider may not delete; the file then stays as the provider left it.
            }
        }
        outcome
    }

    @Composable
    override fun rememberOpener(onPicked: (String?) -> Unit): () -> Unit {
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(uri?.toString()) }
        return { launcher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
    }

    /**
     * Leaving the screen does not stop a restore that started. The picked file is only read, never
     * written or deleted; its copy is kept in the cache folder until the restore ends.
     */
    override suspend fun restore(userId: String, sourceUri: String): RestoreOutcome = withContext(Dispatchers.IO + NonCancellable) {
        restoreAccountExport(database, photos, userId, cacheDir) {
            try {
                resolver.openInputStream(Uri.parse(sourceUri))
            } catch (e: SecurityException) {
                null
            } catch (e: IOException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
        }
    }
}
