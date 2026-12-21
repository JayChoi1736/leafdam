package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val A = "11111111-1111-1111-1111-111111111111"
private const val B = "22222222-2222-2222-2222-222222222222"

/**
 * Photos on their way to the server and back (docs/photo-storage.md), with devices of their own
 * Room file and photo files on one server with the bucket's and sync_write's rules
 * ([FakeSyncServer]). The file goes before its metadata, one photo is one object whatever is
 * resent, a photo never holds back its record's text (P-1), failures are shown and retried, and a
 * new device gets the photos back. Real files and the real Storage API are in the app's
 * PhotoLocalSupabaseTest and scripts/supabase_access_e2e.py.
 */
class PhotoSyncTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFiles = (1..3).map { context.getDatabasePath("photo-sync-test-$it.db") }
    private val day = LocalDate.parse("2027-01-12").toEpochDays()
    private val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val server = FakeSyncServer(session = null)
    private val opened = mutableListOf<LeafdamDatabase>()
    private val jpeg = ByteArray(5_000) { (it % 251).toByte() }

    @BeforeTest
    @AfterTest
    fun deleteDatabases() {
        opened.forEach { it.close() }
        opened.clear()
        dbFiles.forEach { context.deleteDatabase(it.absolutePath) }
        dbFiles.forEach { File(context.cacheDir, "photo-sync-${it.nameWithoutExtension}").deleteRecursively() }
    }

    /** One device: its own Room file, photo files and session on the shared server. */
    private inner class Device(number: Int, val files: PhotoFiles = MemoryPhotoFiles()) {
        val file: File = dbFiles[number - 1]
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, file.absolutePath).buildLeafdamDatabase().also { opened += it }
        val client = server.client(null)
        val queue = ChangeQueue(db, client, files) { now }

        suspend fun signIn(userId: String) {
            client.session = userId
            AccountPartitions(db).signedIn(userId)
        }

        /** A plant with a growth note carrying photo [photoId] whose file is [bytes], saved here. */
        suspend fun notePhoto(photoId: String, bytes: ByteArray = jpeg, mimeType: String? = "image/jpeg", memo: String = "새 잎"): Long {
            val plant = PlantRepository(db).add("몬스테라", "거실")
            (files as? MemoryPhotoFiles)?.files?.set(photoId, bytes)
            val saved = GrowthRepository(db).save("g-$photoId", plant.id, day, memo, photo(photoId, bytes.size, mimeType), now)
            assertIs<GrowthSaveResult.Saved>(saved)
            return plant.id
        }

        suspend fun statuses(): SyncStatuses = db.syncStatuses().first()

        suspend fun serverIdOf(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId
    }

    private fun photo(id: String, size: Int, mimeType: String? = "image/jpeg") = GrowthPhoto(id, "content://media/picker/0/$id", mimeType, size.toLong(), now)

    private fun table(request: JsonObject) = request.getValue("table_name").jsonPrimitive.content

    private fun liveServerPhotos() = server.rowsOf("growth_photos").filter { it["deleted_at"] is JsonNull }

    @Test
    fun aPhotosFileGoesToItsOneObjectBeforeItsMetadataAndAfterItsRecord() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        one.notePhoto("p-1")
        assertEquals(SyncState.WAITING, one.statuses().photo("p-1")?.state, "shown as waiting to upload once saved")

        assertEquals(0, one.queue.send(A))
        assertEquals(listOf("plants", "growth_records", "growth_photos"), server.received.map { table(it.second) })
        val serverId = one.serverIdOf("growth_photos", "p-1")
        assertEquals(listOf("$A/$serverId"), server.uploads, "uploaded once, to <user_id>/<photo id>")
        assertContentEquals(jpeg, server.objects.getValue("$A/$serverId"))
        val meta = liveServerPhotos().single()
        assertEquals("uploaded", meta.getValue("upload_state").jsonPrimitive.content)
        assertEquals("$A/$serverId", meta.getValue("object_path").jsonPrimitive.content)
        assertEquals("5000", meta.getValue("byte_size").jsonPrimitive.content)
        assertNull(one.statuses().photo("p-1"), "nothing left to show once it is on the server")
        assertTrue(one.statuses().photoOnServer("p-1"))
        assertTrue("content://" !in meta.toString(), "the picker URI stays on the device")
    }

    @Test
    fun aFailedUploadNeverHoldsBackTheTextAndIsRetriedToOneObject() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        server.uploadsFail = true
        one.notePhoto("p-1", memo = "새 잎 2장")

        assertEquals(1, one.queue.send(A), "only the photo waits")
        assertEquals(listOf("plants", "growth_records"), server.received.map { table(it.second) }, "P-1: the text went without it")
        assertEquals("새 잎 2장", server.rowsOf("growth_records").single().getValue("memo").jsonPrimitive.content)
        assertEquals(PhotoSyncStatus(SyncState.FAILED), one.statuses().photo("p-1"))
        assertNull(one.statuses().growthRecord("g-p-1"), "the record shows no failure of its own")
        assertNull(one.statuses().anyOfPlant(PlantRepository(one.db).getAll().single().id), "nor does its plant")
        assertEquals(1, one.queue.send(A), "still failing")
        assertTrue(server.objects.isEmpty() && liveServerPhotos().isEmpty(), "no object, no metadata that says there is one")

        // A note written after the photo still goes first: photos never hold back text.
        val plant = PlantRepository(one.db).getAll().single().id
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-2", plant, day, "꽃눈", null, now))
        assertEquals(1, one.queue.send(A))
        assertTrue(server.rowsOf("growth_records").any { it.getValue("memo").jsonPrimitive.content == "꽃눈" })

        // P-4: the state and the file survive a restart.
        one.db.close()
        val again = Device(1, one.files)
        again.client.session = A
        assertEquals(PhotoSyncStatus(SyncState.FAILED), again.statuses().photo("p-1"))

        server.uploadsFail = false
        assertEquals(0, again.queue.send(A))
        assertEquals(1, server.objects.size)
        assertEquals(1, liveServerPhotos().size)
        assertNull(again.statuses().photo("p-1"))
    }

    @Test
    fun aLostUploadAnswerAndALostMetadataAnswerMakeNoSecondObjectOrPhoto() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        one.notePhoto("p-1")

        // PH-03a: the object is stored, its answer never arrives; the next try finds it there.
        server.loseNextUploadAnswer = true
        assertEquals(1, one.queue.send(A))
        assertEquals(PhotoSyncStatus(SyncState.FAILED), one.statuses().photo("p-1"))
        assertEquals(1, server.objects.size)
        // PH-03b: the metadata is written, its answer never arrives; the resend is the same request.
        server.loseNextAnswer = true
        assertEquals(1, one.queue.send(A))
        assertEquals(1, liveServerPhotos().size)
        assertEquals(0, one.queue.send(A))

        val path = "$A/${one.serverIdOf("growth_photos", "p-1")}"
        assertEquals(listOf(path, path), server.uploads, "the same key both times")
        assertEquals(listOf(path), server.objects.keys.toList(), "P-2: one object")
        val photoWrites = server.received.filter { table(it.second) == "growth_photos" }
        assertEquals(2, photoWrites.size)
        assertEquals(photoWrites[0], photoWrites[1], "same request_id and body")
        assertEquals(1L, liveServerPhotos().single().getValue("server_version").jsonPrimitive.content.toLong(), "written once (P-5)")
    }

    @Test
    fun aPhotoTheBucketRefusesStopsUntilTheUserAsksAndTheTextStillGoes() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val big = ByteArray(20 * 1024 * 1024 + 1)
        one.notePhoto("p-big", big)
        assertEquals(1, one.queue.send(A))
        assertEquals(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.TOO_LARGE), one.statuses().photo("p-big"))
        assertEquals(listOf("plants", "growth_records"), server.received.map { table(it.second) })
        assertEquals(1, server.uploads.size)

        // Not tried again by itself, even early.
        assertEquals(1, one.queue.send(A))
        assertEquals(1, one.queue.send(A, early = false))
        assertEquals(1, server.uploads.size, "a refusal is not retried by itself")

        // The user asks: tried once more, refused the same.
        one.queue.retryPhoto("p-big")
        assertEquals(SyncState.WAITING, one.statuses().photo("p-big")?.state)
        assertEquals(1, one.queue.send(A))
        assertEquals(2, server.uploads.size)
        assertEquals(PhotoRefusal.TOO_LARGE, one.statuses().photo("p-big")?.refusal)
        assertTrue(server.objects.isEmpty() && liveServerPhotos().isEmpty())

        // The user replaces it with one the bucket takes: the refused one leaves, the new one goes.
        val plant = PlantRepository(one.db).getAll().single().id
        (one.files as MemoryPhotoFiles).files["p-ok"] = jpeg
        val saved = GrowthRepository(one.db).save("g-p-big", plant, day, "새 잎", photo("p-ok", jpeg.size), now)
        assertIs<GrowthSaveResult.Saved>(saved)
        assertEquals("p-big", saved.droppedPhotoId)
        assertEquals(0, one.queue.send(A))
        assertNull(one.statuses().photo("p-big"))
        assertEquals(listOf("$A/${one.serverIdOf("growth_photos", "p-ok")}"), server.objects.keys.toList())
        assertEquals(1, liveServerPhotos().size)
    }

    @Test
    fun aNonImageAndAMissingFileAreRefusedForGoodWithTheirReason() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        one.notePhoto("p-text", mimeType = "text/plain")
        assertEquals(1, one.queue.send(A))
        assertEquals(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.NOT_AN_IMAGE), one.statuses().photo("p-text"))

        val two = Device(2)
        two.signIn(B)
        two.notePhoto("p-gone")
        (two.files as MemoryPhotoFiles).files.remove("p-gone")
        assertEquals(1, two.queue.send(B))
        assertEquals(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.FILE_MISSING), two.statuses().photo("p-gone"))
        assertEquals(listOf("plants", "growth_records"), server.received.filter { it.second.toString().contains(B) }.map { table(it.second) })

        // The file comes back (restored by the user): asking again uploads it.
        (two.files as MemoryPhotoFiles).files["p-gone"] = jpeg
        two.queue.retryPhoto("p-gone")
        assertEquals(0, two.queue.send(B))
        assertEquals(1, server.objects.keys.count { it.startsWith("$B/") })
        assertTrue(server.objects.keys.none { it.startsWith("$A/") }, "A's refused photo never got an object")
    }

    @Test
    fun replacingAndRemovingAnUploadedPhotoDeletesItsObjectThenItsMetadata() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = one.notePhoto("p-1")
        assertEquals(0, one.queue.send(A))
        val first = "$A/${one.serverIdOf("growth_photos", "p-1")}"
        val firstId = one.serverIdOf("growth_photos", "p-1")

        (one.files as MemoryPhotoFiles).files["p-2"] = jpeg.reversedArray()
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-p-1", plant, day, "새 잎", photo("p-2", jpeg.size), now))
        assertEquals(0, one.queue.send(A))
        val second = "$A/${one.serverIdOf("growth_photos", "p-2")}"
        assertEquals(listOf(second), server.objects.keys.toList(), "the old object is gone, the new one is up")
        val old = server.rowsOf("growth_photos").single { it.getValue("id").jsonPrimitive.content == firstId }
        assertTrue(old["deleted_at"] !is JsonNull, "the old metadata is a tombstone")
        assertEquals(1, liveServerPhotos().size, "one live photo per record")
        assertNull(one.db.syncDao().row("growth_photos", "p-1"), "the old photo is forgotten here")
        assertFalse(first in server.objects)

        // Removing it: the object goes, then the metadata.
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-p-1", plant, day, "새 잎", null, now))
        assertEquals(0, one.queue.send(A))
        assertTrue(server.objects.isEmpty())
        assertTrue(liveServerPhotos().isEmpty())
        assertEquals("새 잎", server.rowsOf("growth_records").single().getValue("memo").jsonPrimitive.content)
    }

    @Test
    fun aPhotoRemovedBeforeItWasSentLeavesNothingOnTheServer() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        server.uploadsFail = true
        val plant = one.notePhoto("p-1")
        assertEquals(1, one.queue.send(A))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-p-1", plant, day, "새 잎", null, now))
        server.uploadsFail = false
        assertEquals(0, one.queue.send(A))
        assertTrue(server.objects.isEmpty())
        assertTrue(server.rowsOf("growth_photos").isEmpty(), "no metadata, not even a tombstone")
        assertNull(one.statuses().photo("p-1"))
        assertNull(one.db.syncDao().row("growth_photos", "p-1"))
    }

    @Test
    fun twoDevicesPuttingAPhotoOnTheSameNoteEndInAConflictNotEndlessRetries() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = one.notePhoto("p-1")
        // The note goes up without its photo first: the photo keeps failing for now.
        server.uploadsFail = true
        assertEquals(1, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        two.queue.pull(A)
        val twoPlant = PlantRepository(two.db).getAll().single().id
        val note = GrowthRepository(two.db).recordsFor(twoPlant).single()
        server.uploadsFail = false
        (two.files as MemoryPhotoFiles).files["p-9"] = jpeg
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(two.db).save(note.id, twoPlant, day, note.memo, photo("p-9", jpeg.size), now))
        assertEquals(0, two.queue.send(A), "device two's photo is up first")

        assertEquals(1, one.queue.send(A))
        assertEquals(PhotoSyncStatus(SyncState.CONFLICT), one.statuses().photo("p-1"), "shown as a conflict, not a failure")
        val writes = server.received.size
        assertEquals(1, one.queue.send(A))
        assertEquals(writes, server.received.size, "a conflict waits for the user: nothing is sent again")
        assertEquals(1, liveServerPhotos().size)
        assertTrue(GrowthRepository(one.db).recordsFor(plant).single().photo != null, "P-3: the photo stays on device one")
    }

    @Test
    fun aNewDeviceGetsThePhotosBackThroughTheServerAndAnotherAccountGetsNone() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        one.notePhoto("p-1")
        assertEquals(0, one.queue.send(A))

        val homeDir = File(context.cacheDir, "photo-sync-${dbFiles[1].nameWithoutExtension}")
        val two = Device(2, AndroidGrowthPhotos(context, filesDir = File(homeDir, "files"), cacheDir = File(homeDir, "cache")))
        two.signIn(A)
        assertEquals(3, two.queue.pull(A)?.written, "plant, note and photo")
        val note = GrowthRepository(two.db).recordsFor(PlantRepository(two.db).getAll().single().id).single()
        val restored = assertNotNull(note.photo)
        assertEquals(jpeg.size.toLong() to "image/jpeg", restored.byteSize to restored.mimeType)
        assertTrue(two.statuses().photoOnServer(restored.id))
        assertNull(two.statuses().photo(restored.id), "nothing to upload: it came from the server")
        assertFalse(two.files.has(restored.id), "metadata first, file not yet")

        // The download fails: nothing is kept, the next pull tries again.
        server.downloadsFail = true
        assertEquals(0, two.queue.fetchPhotos(A))
        assertFalse(two.files.has(restored.id))
        server.downloadsFail = false
        assertEquals(1, two.queue.fetchPhotos(A))
        assertContentEquals(jpeg, two.files.read(restored.id))
        assertContentEquals(jpeg, File(homeDir, "files/growth-photos/${restored.id}").readBytes(), "a real file in the device's photos")
        assertEquals(0, two.queue.fetchPhotos(A), "fetched once")
        assertEquals(1, server.downloads.size)
        assertEquals(0, two.queue.count(A), "nothing goes back")
        assertEquals(1, server.objects.size)

        // Account B on another device: none of A's photos, nothing to fetch, A's object refused.
        val three = Device(3)
        three.signIn(B)
        assertEquals(0, three.queue.pull(B)?.written)
        assertEquals(0, three.queue.fetchPhotos(B))
        assertNull(three.client.downloadPhoto("$A/${one.serverIdOf("growth_photos", "p-1")}"), "B's session cannot fetch A's object")
        assertNull(three.queue.pull(A), "A's rows need A's session")
        assertEquals(0, three.queue.fetchPhotos(A), "and so do A's files")
    }

    @Test
    fun aPhotoFromBeforeTheUpgradeComesBackFromThePathItsMetadataNamesAndIsDeletedThere() = runBlocking {
        // The server kept this photo from before its photo storage migration, at <user_id>/<photo id>.jpg.
        val one = Device(1)
        one.signIn(A)
        val plant = PlantRepository(one.db).add("고무나무", "거실")
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-1", plant.id, day, "예전 메모", null, now))
        assertEquals(0, one.queue.send(A))
        val oldId = "63000000-0000-4000-8000-0000000000c1"
        val oldPath = "$A/$oldId.jpg"
        server.photoFromBefore(A, oldId, one.serverIdOf("growth_records", "g-1"), oldPath, jpeg)

        // A new device gets the note, the photo and its file from that path.
        val two = Device(2)
        two.signIn(A)
        assertEquals(3, two.queue.pull(A)?.written, "plant, note and photo")
        val twoPlant = PlantRepository(two.db).getAll().single().id
        val note = GrowthRepository(two.db).recordsFor(twoPlant).single()
        assertEquals("예전 메모", note.memo)
        val restored = assertNotNull(note.photo)
        assertEquals(1, two.queue.fetchPhotos(A))
        assertEquals(listOf(oldPath), server.downloads)
        assertContentEquals(jpeg, two.files.read(restored.id))

        // After a restart, removing the photo deletes that object, then marks its metadata deleted.
        two.db.close()
        val again = Device(2, two.files)
        again.client.session = A
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(again.db).save(note.id, twoPlant, day, note.memo, null, now))
        assertEquals(0, again.queue.send(A))
        assertTrue(server.objects.isEmpty(), "the old object is gone")
        assertTrue(liveServerPhotos().isEmpty(), "its metadata is a tombstone")
        assertEquals("예전 메모", server.rowsOf("growth_records").single().getValue("memo").jsonPrimitive.content)
    }

    @Test
    fun aPhotoDeletedElsewhereLeavesTheDeviceAndItsFileIsDropped() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = one.notePhoto("p-1")
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        two.queue.pull(A)
        assertEquals(1, two.queue.fetchPhotos(A))
        val restoredId = GrowthRepository(two.db).recordsFor(PlantRepository(two.db).getAll().single().id).single().photo!!.id

        // Device one removes the photo; device two's pull takes it off and names its file to delete.
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-p-1", plant, day, "새 잎", null, now))
        assertEquals(0, one.queue.send(A))
        val pulled = assertNotNull(two.queue.pull(A))
        assertEquals(listOf(restoredId), pulled.droppedPhotoIds)
        assertNull(GrowthRepository(two.db).recordsFor(PlantRepository(two.db).getAll().single().id).single().photo)
        assertEquals(0, two.queue.count(A))
    }
}
