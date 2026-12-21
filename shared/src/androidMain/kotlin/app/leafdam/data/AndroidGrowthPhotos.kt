package app.leafdam.data

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Largest photo copied into the app: 20 MiB. */
const val MAX_GROWTH_PHOTO_BYTES = 20L * 1024 * 1024

private val PHOTO_ID = Regex("[A-Za-z0-9-]{1,64}")

/**
 * [GrowthPhotos] on Android. Staging lives in the cache dir (the system may clear it; an
 * unsaved pick is then gone and the form says so), kept files in `files/growth-photos/<id>`.
 * Only `content:` URIs from the picker are read. [filesDir] and [cacheDir] default to the app's;
 * tests give a second device of their own.
 */
class AndroidGrowthPhotos(
    context: Context,
    private val maxBytes: Long = MAX_GROWTH_PHOTO_BYTES,
    filesDir: File = context.applicationContext.filesDir,
    cacheDir: File = context.applicationContext.cacheDir,
) : GrowthPhotos {
    private val appContext = context.applicationContext
    private val stagingDir = File(cacheDir, "growth-photo-staging")
    private val keptDir = File(filesDir, "growth-photos")

    @Composable
    override fun rememberPicker(onPicked: (String?) -> Unit): () -> Unit {
        val launcher = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> onPicked(uri?.toString()) }
        return { launcher.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
    }

    override suspend fun stage(sourceUri: String, photoId: String, nowMillis: Long): PhotoPick = withContext(Dispatchers.IO) {
        val staged = staged(photoId)
        val part = File(stagingDir, "$photoId.part")
        val uri = Uri.parse(sourceUri)
        if (uri.scheme != "content") return@withContext PhotoPick.Unreadable
        try {
            stagingDir.mkdirs()
            val resolver = appContext.contentResolver
            val size = resolver.openInputStream(uri)?.use { input ->
                part.outputStream().use { output -> copyAtMost(input, output, maxBytes) }
            } ?: return@withContext PhotoPick.Unreadable
            when {
                size < 0 -> PhotoPick.TooLarge
                size == 0L -> PhotoPick.Unreadable
                !part.renameTo(staged) -> PhotoPick.Unreadable
                else -> PhotoPick.Staged(GrowthPhoto(photoId, sourceUri, resolver.getType(uri), size, nowMillis))
            }
        } catch (e: SecurityException) {
            PhotoPick.Denied
        } catch (e: IOException) {
            PhotoPick.Unreadable
        } catch (e: IllegalArgumentException) {
            PhotoPick.Unreadable
        } finally {
            part.delete()
        }
    }

    override suspend fun keep(photoId: String): Boolean = withContext(Dispatchers.IO) {
        val kept = kept(photoId)
        if (kept.isFile) return@withContext true
        keptDir.mkdirs()
        staged(photoId).renameTo(kept) && kept.isFile
    }

    override suspend fun discardStaged(photoId: String) {
        withContext(Dispatchers.IO) { staged(photoId).delete() }
    }

    override suspend fun delete(photoId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            Files.deleteIfExists(kept(photoId).toPath()) // false: already missing, which is gone too
            true
        } catch (e: IOException) {
            false
        }
    }

    override suspend fun read(photoId: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            kept(photoId).takeIf { it.isFile }?.readBytes()
        } catch (e: IOException) {
            null
        }
    }

    override suspend fun has(photoId: String): Boolean = withContext(Dispatchers.IO) { kept(photoId).isFile }

    override suspend fun store(photoId: String, bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val kept = kept(photoId)
        if (kept.isFile) return@withContext true
        val part = File(keptDir, "$photoId.part")
        try {
            keptDir.mkdirs()
            part.writeBytes(bytes)
            part.renameTo(kept) && kept.isFile
        } catch (e: IOException) {
            false
        } finally {
            part.delete()
        }
    }

    override suspend fun load(photoId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val file = kept(photoId).takeIf { it.isFile } ?: staged(photoId).takeIf { it.isFile } ?: return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_DECODED_SIDE) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }

    private fun staged(photoId: String) = File(stagingDir, checkedId(photoId))

    private fun kept(photoId: String) = File(keptDir, checkedId(photoId))

    /** Photo ids name files, so only plain ids are accepted: no path separators or dots. */
    private fun checkedId(photoId: String): String {
        require(PHOTO_ID.matches(photoId)) { "Invalid photo id '$photoId'" }
        return photoId
    }

    /** Copies up to [limit] bytes; returns the count, or -1 when the input is longer. */
    private fun copyAtMost(input: java.io.InputStream, output: java.io.OutputStream, limit: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            total += read
            if (total > limit) return -1
            output.write(buffer, 0, read)
        }
    }

    private companion object {
        /** Thumbnails need no more than this many pixels on the long side. */
        const val MAX_DECODED_SIDE = 1024
    }
}
