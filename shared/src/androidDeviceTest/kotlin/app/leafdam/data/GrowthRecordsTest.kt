package app.leafdam.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.system.Os
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Growth records against the real Room file and photo copies against the real content resolver
 * and app storage (docs/growth-records.md). Picked photos are real MediaStore items this test
 * inserts, so their URIs are `content:` URIs like the picker's.
 */
class GrowthRecordsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("growth-records-test.db")
    private val stagingDir = File(context.cacheDir, "growth-photo-staging")
    private val keptDir = File(context.filesDir, "growth-photos")
    private val inserted = mutableListOf<Uri>()

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun cleanUp() {
        context.deleteDatabase(dbFile.absolutePath)
        stagingDir.deleteRecursively()
        keptDir.deleteRecursively()
        inserted.forEach { context.contentResolver.delete(it, null, null) }
        inserted.clear()
    }

    /** Inserts a [width]x[height] PNG into MediaStore and returns its content URI. */
    private fun insertImage(width: Int = 40, height: Int = 30): Uri =
        insertItem(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.encoded(Bitmap.CompressFormat.PNG))

    /** Inserts [bytes] into MediaStore as an image, whatever they are, and returns its content URI. */
    private fun insertItem(bytes: ByteArray): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "leafdam-test-${System.nanoTime()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        inserted += uri
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
        return uri
    }

    private fun Bitmap.encoded(format: Bitmap.CompressFormat): ByteArray =
        ByteArrayOutputStream().also { compress(format, 90, it) }.toByteArray()

    private fun sizeOf(uri: Uri): Long = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes().size.toLong() }

    private fun photo(id: String, at: Long = 1) = GrowthPhoto(id, "content://media/external/images/media/$id", "image/png", 10, at)

    // --- Photo copies -------------------------------------------------------------------------

    @Test
    fun pickedPhotoIsCopiedByteForByteAndKeptAfterTheOriginalIsDeleted() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        val source = insertImage()
        val bytes = checkNotNull(context.contentResolver.openInputStream(source)).use { it.readBytes() }

        val picked = photos.stage(source.toString(), "p-1", 1_000)
        assertEquals(PhotoPick.Staged(GrowthPhoto("p-1", source.toString(), "image/png", bytes.size.toLong(), 1_000)), picked)
        assertTrue(bytes.contentEquals(File(stagingDir, "p-1").readBytes()))
        assertFalse(File(stagingDir, "p-1.part").exists())

        assertTrue(photos.keep("p-1"))
        assertFalse(File(stagingDir, "p-1").exists())
        assertTrue(bytes.contentEquals(File(keptDir, "p-1").readBytes()))
        assertTrue(photos.keep("p-1"), "keeping again is a no-op that still reports the kept file")

        // The original disappears (deleted in the gallery, or access revoked): the copy stays.
        assertEquals(1, context.contentResolver.delete(source, null, null))
        inserted.remove(source)
        val image = assertNotNull(photos.load("p-1"))
        assertEquals(40, image.width)
        assertEquals(30, image.height)
    }

    @Test
    fun deniedAccessGoneItemsAndNonContentUrisAttachNothing() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        // Reading contacts needs READ_CONTACTS, which the app never asks for.
        assertEquals(PhotoPick.Denied, photos.stage("content://com.android.contacts/contacts/1/photo", "p-1", 1))
        // No provider with this authority.
        assertEquals(PhotoPick.Unreadable, photos.stage("content://app.leafdam.missing/images/1", "p-2", 1))
        // A picked item that was deleted before it could be read.
        val gone = insertImage()
        context.contentResolver.delete(gone, null, null)
        inserted.remove(gone)
        assertEquals(PhotoPick.Unreadable, photos.stage(gone.toString(), "p-3", 1))
        // Only content URIs are read.
        val file = File(context.cacheDir, "plain.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals(PhotoPick.Unreadable, photos.stage(Uri.fromFile(file).toString(), "p-4", 1))
        assertEquals(PhotoPick.Unreadable, photos.stage("not a uri", "p-5", 1))
        file.delete()

        assertEquals(emptyList(), stagingDir.list()?.toList().orEmpty())
        assertFalse(photos.keep("p-1"))
        assertNull(photos.load("p-1"))
    }

    /** The size and type of a cut-off picture can still be read, and Android draws what is there of it. */
    @Test
    fun aPickThatIsNoWholePhotoIsRefusedAndLeavesNoCopy() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        val random = Random(1)
        val picture = Bitmap.createBitmap(IntArray(400 * 300) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }, 400, 300, Bitmap.Config.ARGB_8888)
        val jpeg = picture.encoded(Bitmap.CompressFormat.JPEG)
        val png = picture.encoded(Bitmap.CompressFormat.PNG)
        val cutOff = mapOf(
            "a JPEG with little more than its header" to jpeg.copyOf(1_000),
            "half a JPEG" to jpeg.copyOf(jpeg.size / 2),
            "half a PNG" to png.copyOf(png.size / 2),
            "a PNG damaged in the middle" to png.copyOf().also { it.fill(0x55, png.size / 2, png.size / 2 + 1_000) },
        )
        for ((what, bytes) in cutOff) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            assertEquals(400 to 300, bounds.outWidth to bounds.outHeight, "$what has a header that can be read")
        }
        for ((what, bytes) in cutOff + mapOf("text" to "not an image".encodeToByteArray(), "an empty file" to ByteArray(0))) {
            assertEquals(PhotoPick.Unreadable, photos.stage(insertItem(bytes).toString(), "p-1", 1), what)
            assertEquals(emptyList(), stagingDir.list()?.toList().orEmpty(), what)
        }
        for (whole in listOf(jpeg, png)) assertIs<PhotoPick.Staged>(photos.stage(insertItem(whole).toString(), "p-1", 1))
    }

    @Test
    fun photoAtTheLimitIsCopiedAndOneByteMoreIsRefused() = runBlocking {
        val source = insertImage()
        val size = sizeOf(source)
        assertIs<PhotoPick.Staged>(AndroidGrowthPhotos(context, maxBytes = size).stage(source.toString(), "p-1", 1))
        assertEquals(PhotoPick.TooLarge, AndroidGrowthPhotos(context, maxBytes = size - 1).stage(source.toString(), "p-2", 1))
        assertEquals(listOf("p-1"), stagingDir.list()?.toList())
    }

    @Test
    fun discardDeleteAndUnreadableFiles() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        val source = insertImage()
        photos.stage(source.toString(), "p-1", 1)
        photos.discardStaged("p-1")
        assertFalse(photos.keep("p-1"), "a discarded pick cannot be kept")

        photos.stage(source.toString(), "p-2", 1)
        assertTrue(photos.keep("p-2"))
        photos.discardStaged("p-2")
        assertNotNull(photos.load("p-2"), "discarding staging never touches kept files")
        assertTrue(photos.delete("p-2"))
        assertNull(photos.load("p-2"))

        keptDir.mkdirs()
        File(keptDir, "p-3").writeText("not an image")
        assertNull(photos.load("p-3"))
    }

    /** ACC-08: a file already missing counts as deleted; one storage refused to delete does not, and it stays. */
    @Test
    fun deleteTellsAMissingFileFromOneStorageRefused() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        assertTrue(photos.delete("p-0"), "no kept folder yet: nothing is left")
        assertTrue(photos.store("p-1", byteArrayOf(1)))
        assertTrue(photos.delete("p-1"), "deleted now")
        assertFalse(photos.has("p-1"))
        assertTrue(photos.delete("p-1"), "already missing")

        assertTrue(photos.store("p-2", byteArrayOf(2)))
        Os.chmod(keptDir.path, 0b101_000_000) // r-x: files in it can be read but not deleted
        try {
            assertFalse(photos.delete("p-2"), "storage refused")
        } finally {
            Os.chmod(keptDir.path, 0b111_000_000)
        }
        assertTrue(photos.has("p-2"), "the refused file is still there")
        assertTrue(photos.delete("p-2"), "deleted once storage lets go")
        assertFalse(photos.has("p-2"))
    }

    @Test
    fun photoIdsThatCouldLeaveTheDirectoryAreRejected() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        listOf("../p", "a/b", "", "p.1").forEach { id ->
            assertFailsWith<IllegalArgumentException>(id) { photos.load(id) }
            assertFailsWith<IllegalArgumentException>(id) { photos.delete(id) }
        }
    }

    // --- Records ------------------------------------------------------------------------------

    @Test
    fun recordsAreSavedEditedAndReadBackPerPlantAcrossReopening() = runBlocking {
        val first = open()
        val monstera = PlantRepository(first).add("몬스테라")
        val stucky = PlantRepository(first).add("스투키")
        val growth = GrowthRepository(first)

        val memoOnly = growth.save("g-1", monstera.id, 20830, "새 잎 2장", null, 100)
        assertEquals(GrowthSaveResult.Saved(GrowthRecord("g-1", monstera.id, 20830, "새 잎 2장", null, 100), null), memoOnly)
        growth.save("g-2", monstera.id, 20831, "", photo("p-1"), 200)
        growth.save("g-3", monstera.id, 20830, "같은 날 나중", null, 300)
        growth.save("g-4", stucky.id, 20831, "스투키 메모", photo("p-2"), 400)

        // Newest date first, the later written first on the same date; each plant sees only its own.
        assertEquals(listOf("g-2", "g-3", "g-1"), growth.recordsFor(monstera.id).map { it.id })
        assertEquals(listOf("g-4"), growth.recordsFor(stucky.id).map { it.id })
        assertEquals(photo("p-1"), growth.get(monstera.id, "g-2")?.photo)
        assertNull(growth.get(stucky.id, "g-2"), "a record is not reachable through another plant")

        // Edit: new date and memo, photo replaced; the dropped photo is reported once.
        val edited = growth.save("g-2", monstera.id, 20829, "잎이 커졌다", photo("p-3"), 500)
        assertEquals(
            GrowthSaveResult.Saved(GrowthRecord("g-2", monstera.id, 20829, "잎이 커졌다", photo("p-3"), 200, 500), "p-1"),
            edited,
        )
        val again = growth.save("g-2", monstera.id, 20829, "잎이 커졌다", photo("p-3"), 600)
        assertNull((again as GrowthSaveResult.Saved).droppedPhotoId)
        first.close()

        val reopened = open()
        val after = GrowthRepository(reopened)
        assertEquals(
            listOf(
                GrowthRecord("g-3", monstera.id, 20830, "같은 날 나중", null, 300),
                GrowthRecord("g-1", monstera.id, 20830, "새 잎 2장", null, 100),
                GrowthRecord("g-2", monstera.id, 20829, "잎이 커졌다", photo("p-3"), 200, 600),
            ),
            after.recordsFor(monstera.id),
        )
        assertEquals(listOf(GrowthRecord("g-4", stucky.id, 20831, "스투키 메모", photo("p-2"), 400)), after.recordsFor(stucky.id))

        // Removing the photo keeps the memo and reports the photo to delete.
        val removed = after.save("g-2", monstera.id, 20829, "잎이 커졌다", null, 700)
        assertEquals("p-3", (removed as GrowthSaveResult.Saved).droppedPhotoId)
        assertNull(after.get(monstera.id, "g-2")?.photo)
        reopened.close()
    }

    @Test
    fun aPlantIsShownWithItsNewestPhotoAndOnlyInItsOwnPartition() = runBlocking {
        val database = open()
        val plants = PlantRepository(database)
        val growth = GrowthRepository(database)
        val monstera = plants.add("몬스테라").id
        val snake = plants.add("스투키").id
        plants.add("고무나무")
        growth.save("g-old", monstera, 100, "", photo("p-old"), 1)
        growth.save("g-new", monstera, 120, "", photo("p-new"), 2)
        growth.save("g-late", monstera, 110, "늦게 적은 기록", photo("p-late"), 3)
        growth.save("g-text", monstera, 130, "사진 없음", null, 4)
        growth.save("g-first", snake, 100, "", photo("p-first"), 5)
        growth.save("g-second", snake, 100, "", photo("p-second"), 6)
        assertEquals(mapOf(monstera to "p-new", snake to "p-second"), growth.covers())
        for ((plant, cover) in growth.covers()) {
            assertEquals(cover, growth.recordsFor(plant).firstNotNullOf { it.photo }.id, "the detail shows the same picture")
        }

        AccountPartitions(database).show(Partition.Account("22222222-2222-2222-2222-222222222222"))
        assertEquals(emptyMap(), growth.covers())
        database.close()
    }

    @Test
    fun aPhotoIsReadNoLargerThanAskedFor() = runBlocking {
        val photos = AndroidGrowthPhotos(context)
        photos.stage(insertImage(800, 600).toString(), "p-1", 1)
        assertEquals(800, assertNotNull(photos.load("p-1")).width)
        val small = assertNotNull(photos.load("p-1", maxSide = 150))
        assertEquals(200 to 150, small.width to small.height)
    }

    @Test
    fun invalidSavesChangeNothing() = runBlocking {
        val db = open()
        val monstera = PlantRepository(db).add("몬스테라")
        val stucky = PlantRepository(db).add("스투키")
        val growth = GrowthRepository(db)
        growth.save("g-1", monstera.id, 20830, "메모", photo("p-1"), 1)

        assertEquals(GrowthSaveResult.OtherPlant, growth.save("g-1", stucky.id, 20830, "가로채기", null, 2))
        assertFailsWith<IllegalArgumentException> { growth.save("", monstera.id, 20830, "메모", null, 2) }
        assertFailsWith<IllegalArgumentException> { growth.save("g-2", monstera.id, 20830, " ", null, 2) }
        assertFailsWith<IllegalArgumentException> {
            growth.save("g-2", monstera.id, 20830, "가".repeat(MAX_GROWTH_MEMO_LENGTH + 1), null, 2)
        }
        assertFailsWith<Exception> { growth.save("g-2", 999, 20830, "없는 식물", null, 2) }
        // One photo belongs to one record.
        assertFailsWith<Exception> { growth.save("g-3", monstera.id, 20830, "같은 사진", photo("p-1"), 2) }

        assertEquals(listOf(GrowthRecord("g-1", monstera.id, 20830, "메모", photo("p-1"), 1)), growth.recordsFor(monstera.id))
        assertEquals(emptyList(), growth.recordsFor(stucky.id))
        db.close()
    }

    @Test
    fun growthWritesLeaveWateringScheduleAndHistoryUntouched() = runBlocking {
        val db = open()
        val plant = PlantRepository(db).add("몬스테라")
        WateringScheduleRepository(db).save(WateringSchedule(plant.id, 3, 20830))
        val seoul = kotlinx.datetime.TimeZone.of("Asia/Seoul")
        WateringRepository(db).close(plant.id, 20830, WateringEventKind.COMPLETED, "w-1", 1_799_708_400_000, seoul)
        val schedule = WateringScheduleRepository(db).scheduleFor(plant.id)
        val history = WateringRepository(db).historyFor(plant.id)

        val growth = GrowthRepository(db)
        growth.save("g-1", plant.id, 20830, "메모", photo("p-1"), 1)
        growth.save("g-1", plant.id, 20829, "수정", null, 2)
        runCatching { growth.save("g-2", plant.id, 20830, " ", null, 3) }

        assertEquals(schedule, WateringScheduleRepository(db).scheduleFor(plant.id))
        assertEquals(history, WateringRepository(db).historyFor(plant.id))
        db.close()
    }
}
