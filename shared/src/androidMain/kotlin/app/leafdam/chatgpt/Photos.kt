package app.leafdam.chatgpt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.roundToInt

private const val LONG_SIDE = 1280
private const val QUALITY = 85

/**
 * Makes the small, upright JPEG that may leave the phone from [bytes] of any picture Android can read, else null.
 * Its date is [day]; when that is null, the camera's date, or [today] without a usable one.
 */
internal fun smallPhoto(bytes: ByteArray, day: Long?, today: Long): Photo? {
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
    val longSide = max(size.outWidth, size.outHeight)
    if (longSide <= 0) return null
    val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(max(1, longSide / LONG_SIDE)) }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val exif = try {
        ExifInterface(ByteArrayInputStream(bytes))
    } catch (e: IOException) {
        null
    }
    val upright = redraw(decoded, exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) ?: 0)
    decoded.recycle()
    val jpeg = ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
    val taken = day ?: exif?.let(::dateOf)?.takeIf { it <= today } ?: today
    return Photo(withoutMetadata(jpeg), upright.width, upright.height, taken).also { upright.recycle() }
}

/**
 * Draws the picture onto a new bitmap. A copy made by drawing holds only pixels: no brightness map of an HDR photo and
 * no wide colour profile, which the JPEG writer would otherwise add as extra data.
 */
private fun redraw(source: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> matrix.apply { postRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> matrix.apply { postRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
    }
    val scale = minOf(1f, LONG_SIDE / max(source.width, source.height).toFloat())
    matrix.postScale(scale, scale)
    val area = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat()).also(matrix::mapRect)
    matrix.postTranslate(-area.left, -area.top)
    val target = Bitmap.createBitmap(max(1, area.width().roundToInt()), max(1, area.height().roundToInt()), Bitmap.Config.ARGB_8888)
    Canvas(target).apply {
        drawColor(Color.WHITE)
        drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    return target
}

private fun dateOf(exif: ExifInterface): Long? {
    val text = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME) ?: return null
    val parts = text.take(10).split(':').map { it.toIntOrNull() ?: return null }
    if (parts.size != 3) return null
    return try {
        LocalDate.of(parts[0], parts[1], parts[2]).toEpochDay()
    } catch (e: DateTimeException) {
        null
    }
}
