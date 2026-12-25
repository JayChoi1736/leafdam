package app.leafdam.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A camera's note on how a photo lies is followed when the app reads it ([AndroidGrowthPhotos.load]). */
class PhotoOrientationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val home = File(context.cacheDir, "photo-orientation-test")
    private val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))

    @BeforeTest
    @AfterTest
    fun cleanUp() {
        home.deleteRecursively()
    }

    /** A 40x20 JPEG, left half red and right half blue, with [orientation] in its EXIF. */
    private fun jpeg(orientation: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        Canvas(bitmap).drawRect(0f, 0f, 20f, 20f, Paint().apply { color = Color.RED })
        val file = File(home.apply { mkdirs() }, "source.jpg")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        return file.readBytes()
    }

    private suspend fun load(orientation: Int): Bitmap {
        assertTrue(photos.store("p-1", jpeg(orientation)))
        return assertNotNull(photos.load("p-1")).asAndroidBitmap()
    }

    /** JPEG shifts colors a little, so a pixel counts as the color it is close to. */
    private fun Bitmap.colorAt(x: Int, y: Int): String {
        val pixel = getPixel(x, y)
        return when {
            Color.red(pixel) > 200 && Color.blue(pixel) < 60 -> "red"
            Color.blue(pixel) > 200 && Color.red(pixel) < 60 -> "blue"
            else -> "#${Integer.toHexString(pixel)}"
        }
    }

    @Test
    fun aPhotoNotedAsUprightStaysAsItIs() = runBlocking {
        val photo = load(ExifInterface.ORIENTATION_NORMAL)
        assertEquals(40 to 20, photo.width to photo.height)
        assertEquals("red" to "blue", photo.colorAt(5, 10) to photo.colorAt(35, 10))
    }

    @Test
    fun aPhotoLyingOnItsSideIsTurnedAQuarter() = runBlocking {
        val photo = load(ExifInterface.ORIENTATION_ROTATE_90)
        assertEquals(20 to 40, photo.width to photo.height)
        assertEquals("red" to "blue", photo.colorAt(10, 5) to photo.colorAt(10, 35))
    }

    @Test
    fun anUpsideDownPhotoIsTurnedAround() = runBlocking {
        val photo = load(ExifInterface.ORIENTATION_ROTATE_180)
        assertEquals(40 to 20, photo.width to photo.height)
        assertEquals("blue" to "red", photo.colorAt(5, 10) to photo.colorAt(35, 10))
    }

    @Test
    fun aMirroredPhotoIsMirroredBack() = runBlocking {
        val photo = load(ExifInterface.ORIENTATION_FLIP_HORIZONTAL)
        assertEquals(40 to 20, photo.width to photo.height)
        assertEquals("blue" to "red", photo.colorAt(5, 10) to photo.colorAt(35, 10))
    }

    @Test
    fun aPhotoIsRecentOnlyOnceItWasLoaded() = runBlocking {
        assertTrue(photos.store("p-1", jpeg(ExifInterface.ORIENTATION_ROTATE_90)))
        assertNull(photos.recent("p-1", 1024))
        val loaded = assertNotNull(photos.load("p-1", 1024))
        assertSame(loaded, photos.recent("p-1", 1024))
    }
}
