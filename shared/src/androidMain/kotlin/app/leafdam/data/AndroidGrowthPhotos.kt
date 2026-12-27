package app.leafdam.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.LruCache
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

/** The px a picked photo is decoded at to see that it can be read. */
private const val CHECKED_SIDE = 1024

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

    /** Decoded photos, so that scrolling back or returning to a list draws them at once. At most an eighth of the app's memory. */
    private val decoded = object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }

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
                !isWholePhoto(part) || !part.renameTo(staged) -> PhotoPick.Unreadable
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

    override suspend fun load(photoId: String, maxSide: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val file = kept(photoId).takeIf { it.isFile } ?: staged(photoId).takeIf { it.isFile } ?: return@withContext null
        recent(photoId, maxSide)?.let { return@withContext it }
        decode(file, maxSide)?.upright(file)?.asImageBitmap()?.also { decoded.put(decodedKey(photoId, maxSide), it) }
    }

    override fun recent(photoId: String, maxSide: Int): ImageBitmap? = decoded.get(decodedKey(photoId, maxSide))

    private fun decodedKey(photoId: String, maxSide: Int) = "$photoId@$maxSide"

    private fun decode(file: File, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide) })
    }

    /**
     * Whether [load] can show [file] and nothing of the picture is missing. BitmapFactory also answers with a
     * picture for a file that was cut off, and leaves the missing rows empty. ImageDecoder refuses such a file,
     * but Android 8 does not have it, so there a cut-off photo is still taken.
     */
    private fun isWholePhoto(file: File): Boolean {
        if (decode(file, CHECKED_SIDE) == null) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
        return try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, CHECKED_SIDE))
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun sampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    /** A camera stores most photos lying on their side with a note on how to turn them; BitmapFactory ignores the note. */
    private fun Bitmap.upright(file: File): Bitmap {
        val orientation = try {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val (degrees, mirrored) = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0f to true
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f to false
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f to true
            ExifInterface.ORIENTATION_TRANSPOSE -> 270f to true
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f to false
            ExifInterface.ORIENTATION_TRANSVERSE -> 90f to true
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f to false
            else -> return this
        }
        val turn = Matrix().apply {
            if (mirrored) postScale(-1f, 1f)
            postRotate(degrees)
        }
        return Bitmap.createBitmap(this, 0, 0, width, height, turn, true)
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
}
