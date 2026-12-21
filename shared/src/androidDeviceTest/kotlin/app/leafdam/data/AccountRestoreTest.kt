package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val A = "user-a"
private const val B = "user-b"

/** Every row of A's export: 3 plants, 2 watering, 1 fertilizing and 1 repotting schedule, 3 watering, 2 care, 3 growth records, 2 photos. */
private const val ROWS = 17

/** The arrays of data.json, which are the server's tables. */
private val TABLES = listOf(
    "plants", "watering_schedules", "fertilizing_schedules", "repotting_schedules",
    "care_events", "care_completions", "growth_records", "growth_photos",
)

/** Every local table, for "nothing was written" checks. */
private val LOCAL_TABLES = listOf(
    "plants", "watering_schedules", "care_schedules", "watering_events", "care_completions",
    "growth_records", "growth_photos", "sync_rows", "sync_queue", "active_account",
)

/**
 * Restoring an account export (docs/export-format.md) into a real Room file: a reinstalled device
 * gets A's records and photo files back as the same export, they reach the server once through the
 * change queue, restoring again or onto the device that made it adds nothing, and a file of another
 * account, a damaged or changed one, another version or a source that cannot be read writes nothing
 * at all.
 */
class AccountRestoreTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFiles = (1..2).map { context.getDatabasePath("account-restore-test-$it.db") }
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()

    /** 2027-01-12 08:00 in Seoul. */
    private val morning = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val hour = 3_600_000L
    private val minute = 60_000L

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4)
    private val jpeg = ByteArray(5_000) { (it % 251).toByte() }
    private val pngB = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 9, 8, 7, 6, 5)

    private val server = FakeSyncServer(session = A)
    private val opened = mutableListOf<LeafdamDatabase>()
    private val scratch = File(context.cacheDir, "account-restore-test")

    @BeforeTest
    fun emptyScratch() {
        scratch.deleteRecursively()
        assertTrue(scratch.mkdirs())
    }

    @AfterTest
    fun noCopyOfAFileIsLeft() {
        assertEquals(emptyList(), scratch.list().orEmpty().toList())
    }

    @BeforeTest
    @AfterTest
    fun deleteDatabases() {
        opened.forEach { it.close() }
        opened.clear()
        dbFiles.forEach { context.deleteDatabase(it.absolutePath) }
    }

    /** One device: its own Room file and photo files, and A's session on the shared server. */
    private inner class Device(number: Int, val files: MemoryPhotoFiles = MemoryPhotoFiles()) {
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, dbFiles[number - 1].absolutePath)
            .buildLeafdamDatabase().also { opened += it }
        val queue = ChangeQueue(db, server.client(A), files) { morning }

        suspend fun restore(zip: ByteArray, userId: String = A, photos: PhotoFiles = files): RestoreOutcome =
            restoreAccountExport(db, photos, userId, scratch) { ByteArrayInputStream(zip) }

        suspend fun export(): ByteArray {
            val out = ByteArrayOutputStream()
            assertIs<ExportOutcome.Saved>(writeAccountExport(db, files, A, morning, out))
            return out.toByteArray()
        }

        suspend fun serverId(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId

        suspend fun localId(table: String, serverId: String): String? = db.pullDao().localIdOf(table, serverId)

        suspend fun names(): List<String> = PlantRepository(db).getAll().map { it.name }

        /** Every row of every local table as text, sorted per table. */
        suspend fun dump(): List<String> = db.useReaderConnection { connection ->
            LOCAL_TABLES.flatMap { table ->
                connection.usePrepared("SELECT * FROM $table") { row ->
                    buildList {
                        while (row.step()) {
                            add("$table: " + (0 until row.getColumnCount()).joinToString(" | ") { if (row.isNull(it)) "null" else row.getText(it) })
                        }
                    }
                }.sorted()
            }
        }

        suspend fun query(sql: String): List<String> = db.useReaderConnection { connection ->
            connection.usePrepared(sql) { row ->
                buildList { while (row.step()) add((0 until row.getColumnCount()).joinToString(" ") { if (row.isNull(it)) "null" else row.getText(it) }) }
            }
        }

        /** What waits in the change queue, in order: table, op, state and the server's answer. */
        suspend fun queueRows(): List<String> = query("SELECT table_name, op, state, answer FROM sync_queue ORDER BY seq")

        /** Sends until a round leaves nothing or the same count as the round before; returns what still waits. */
        suspend fun sendUntilSettled(): Int {
            var left = queue.send(A)
            repeat(5) {
                if (left == 0) return 0
                val next = queue.send(A)
                if (next == left) return next
                left = next
            }
            return left
        }
    }

    /**
     * The device that makes the export: A's 몬스테라 with every kind of record (a canceled watering and
     * a canceled fertilizing among them) and two photos with files; then B's 스투키; then A's
     * 올리브나무, with a schedule, a watering and a note, and 아레카야자; a guest 고무나무 last.
     * [afterFirstPlant] runs once 몬스테라 has everything.
     */
    private suspend fun source(afterFirstPlant: suspend (Device) -> Unit = {}): Device {
        val device = Device(1)
        val db = device.db
        val partitions = AccountPartitions(db)

        partitions.signedIn(A)
        val monstera = PlantRepository(db).add("몬스테라", "거실")
        WateringScheduleRepository(db).save(WateringSchedule(monstera.id, 3, due))
        val watering = WateringRepository(db)
        assertIs<CloseResult.Closed>(watering.close(monstera.id, due, COMPLETED, "w-a1", morning, seoul))
        assertIs<EditResult.Done>(watering.cancel("w-a1", morning + hour))
        assertIs<CloseResult.Closed>(watering.close(monstera.id, due, COMPLETED, "w-a2", morning + 2 * hour, seoul))
        val care = CareRepository(db)
        care.saveSchedule(CareSchedule(monstera.id, CareType.FERTILIZING, 30, due))
        assertIs<CareCloseResult.Closed>(care.complete(monstera.id, CareType.FERTILIZING, due, "c-a1", morning, seoul))
        assertIs<EditResult.Done>(care.cancel("c-a1", morning + hour))
        assertIs<CareCloseResult.Closed>(care.complete(monstera.id, CareType.FERTILIZING, due, "c-a2", morning + 2 * hour, seoul))
        care.saveSchedule(CareSchedule(monstera.id, CareType.REPOTTING, 365, due))
        val growth = GrowthRepository(db)
        val leaf = GrowthPhoto("p-a1", "content://media/external/images/media/1", "image/png", png.size.toLong(), morning)
        assertIs<GrowthSaveResult.Saved>(growth.save("g-a1", monstera.id, due, "새 잎", leaf, morning))
        assertTrue(device.files.store("p-a1", png))
        val pot = GrowthPhoto("p-a2", "content://media/external/images/media/2", "image/jpeg", jpeg.size.toLong(), morning + minute)
        assertIs<GrowthSaveResult.Saved>(growth.save("g-a2", monstera.id, due, "", pot, morning + minute))
        assertTrue(device.files.store("p-a2", jpeg))
        afterFirstPlant(device)

        partitions.show(Partition.Guest)
        partitions.signedIn(B)
        val stucky = PlantRepository(db).add("스투키")
        WateringScheduleRepository(db).save(WateringSchedule(stucky.id, 7, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(stucky.id, due, COMPLETED, "w-b", morning, seoul))
        val photoB = GrowthPhoto("p-b", "content://media/external/images/media/3", "image/png", pngB.size.toLong(), morning)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-b", stucky.id, due, "스투키 새 순", photoB, morning))
        assertTrue(device.files.store("p-b", pngB))

        partitions.signedIn(A)
        val olive = PlantRepository(db).add("올리브나무", "베란다")
        WateringScheduleRepository(db).save(WateringSchedule(olive.id, 7, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(olive.id, due, COMPLETED, "w-o1", morning + 3 * hour, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-o1", olive.id, due, "가지치기", null, morning + 3 * hour))
        PlantRepository(db).add("아레카야자")

        // Made after both accounts, so no sign-in took it over (AB-1).
        partitions.show(Partition.Guest)
        PlantRepository(db).add("고무나무")
        return device
    }

    /** A new, empty device where A signed in, after a reinstall. */
    private suspend fun fresh(): Device = Device(2).also { AccountPartitions(it.db).signedIn(A) }

    /** The ZIP's entries in order, by name. */
    private fun entriesOf(zip: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(ByteArrayInputStream(zip)).use { input ->
        buildList {
            while (true) {
                val entry = input.nextEntry ?: break
                add(entry.name to input.readBytes())
            }
        }
    }

    /** A ZIP of [entries] in this order. [compressed] false stores each entry's bytes in the file as they are. */
    private fun zipOf(entries: List<Pair<String, ByteArray>>, compressed: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                val entry = ZipEntry(name)
                if (!compressed) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = CRC32().also { it.update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** [zip] rebuilt with entry [name]'s bytes passed through [change]. */
    private fun rebuilt(zip: ByteArray, name: String, change: (ByteArray) -> ByteArray): ByteArray =
        zipOf(entriesOf(zip).map { (entryName, bytes) -> entryName to if (entryName == name) change(bytes) else bytes })

    private fun ByteArray.withOneByteChanged(at: Int = 0): ByteArray = copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }

    /** Where the directory of [zip] starts, as its end record says: the last 22 bytes of a ZIP with no comment. */
    private fun directoryStartOf(zip: ByteArray): Int {
        val end = zip.size - 22
        assertEquals(listOf(0x50, 0x4b, 0x05, 0x06), (0..3).map { zip[end + it].toInt() and 0xff }, "the end record")
        return (0..3).sumOf { (zip[end + 16 + it].toInt() and 0xff) shl (8 * it) }
    }

    /** The ids of each array of [zip]'s data.json. */
    private fun idsOf(zip: ByteArray): Map<String, Set<String>> {
        val data = Json.parseToJsonElement(entriesOf(zip).first().second.decodeToString()).jsonObject
        return TABLES.associateWith { table -> data.getValue(table).jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet() }
    }

    private fun serverIds(): Map<String, Set<String>> =
        TABLES.associateWith { table -> server.rowsOf(table).map { it.getValue("id").jsonPrimitive.content }.toSet() }

    private fun serverCounts(): Map<String, Int> = TABLES.associateWith { server.rowsOf(it).size }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun serverRow(table: String, id: String): JsonObject = server.rowsOf(table).single { it.text("id") == id }

    private val allKept = RestoreOutcome.Restored(plants = 0, photos = 0, added = 0, kept = ROWS, photosWithoutFile = 0)

    @Test
    fun aReinstalledDeviceGetsEveryRecordAndPhotoBackAsTheSameExport() = runBlocking {
        val source = source()
        val zip = source.export()
        val fresh = fresh()

        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 2, added = ROWS, kept = 0, photosWithoutFile = 0), fresh.restore(zip))
        assertContentEquals(zip, fresh.export(), "same dates, zones, history, canceled records, photo bytes, plant order and ids")
        assertEquals(listOf("몬스테라", "올리브나무", "아레카야자"), fresh.names())

        val photo1 = source.serverId("growth_photos", "p-a1")
        val photo2 = source.serverId("growth_photos", "p-a2")
        assertEquals(photo1, fresh.localId("growth_photos", photo1), "a photo is kept here under its own id")
        assertEquals(photo2, fresh.localId("growth_photos", photo2))
        assertEquals(setOf(photo1, photo2), fresh.files.files.keys)
        assertContentEquals(png, fresh.files.files.getValue(photo1))
        assertContentEquals(jpeg, fresh.files.files.getValue(photo2))
        assertEquals(ROWS, fresh.db.syncDao().countRows(A), "every restored row waits to be sent")
    }

    @Test
    fun restoredRowsReachTheServerOnceWithTheirPhotos() = runBlocking {
        val source = source()
        val zip = source.export()
        val fresh = fresh()
        assertIs<RestoreOutcome.Restored>(fresh.restore(zip))

        assertEquals(0, fresh.queue.send(A))
        assertEquals(
            mapOf(
                "plants" to 3, "watering_schedules" to 2, "fertilizing_schedules" to 1, "repotting_schedules" to 1,
                "care_events" to 3, "care_completions" to 2, "growth_records" to 3, "growth_photos" to 2,
            ),
            serverCounts(),
        )
        assertEquals(idsOf(zip), serverIds(), "every row of the file under its own id, once")

        val monstera = source.serverId("plants", "1")
        val olive = source.serverId("plants", "3")
        assertEquals("몬스테라", serverRow("plants", monstera).text("name"))
        assertEquals("거실", serverRow("plants", monstera).text("location"))
        assertEquals("올리브나무", serverRow("plants", olive).text("name"))
        assertEquals("2027-01-15", serverRow("watering_schedules", monstera).text("next_due_on"))
        assertEquals("2027-01-19", serverRow("watering_schedules", olive).text("next_due_on"))
        assertEquals("2027-02-11", serverRow("fertilizing_schedules", monstera).text("next_due_on"))
        assertEquals("2027-01-12", serverRow("repotting_schedules", monstera).text("next_due_on"))
        val canceledWatering = serverRow("care_events", source.serverId("care_events", "w-a1"))
        assertEquals("2027-01-12T00:00:00Z", canceledWatering.text("canceled_at"))
        assertEquals("Asia/Seoul", canceledWatering.text("recorded_zone_id"))
        assertEquals("2027-01-12T00:00:00Z", serverRow("care_completions", source.serverId("care_completions", "c-a1")).text("canceled_at"))
        assertEquals("2027-02-11", serverRow("care_completions", source.serverId("care_completions", "c-a2")).text("due_after_on"))
        assertEquals("가지치기", serverRow("growth_records", source.serverId("growth_records", "g-o1")).text("memo"))

        val photo1 = source.serverId("growth_photos", "p-a1")
        val photo2 = source.serverId("growth_photos", "p-a2")
        assertEquals("$A/$photo2", serverRow("growth_photos", photo2).text("object_path"))
        assertEquals(setOf(photoObjectPath(A, photo1), photoObjectPath(A, photo2)), server.objects.keys)
        assertContentEquals(png, server.objects.getValue(photoObjectPath(A, photo1)))
        assertContentEquals(jpeg, server.objects.getValue(photoObjectPath(A, photo2)))
    }

    @Test
    fun restoringTheSameFileTwiceAddsNothing() = runBlocking {
        val zip = source().export()
        val fresh = fresh()
        assertIs<RestoreOutcome.Restored>(fresh.restore(zip))
        val once = fresh.dump()

        assertEquals(allKept, fresh.restore(zip))
        assertEquals(once, fresh.dump(), "no row, server id or queue item added")
        assertEquals(0, fresh.queue.send(A))
        assertEquals(allKept, fresh.restore(zip))
        assertEquals(0, fresh.queue.send(A))
        assertEquals(idsOf(zip), serverIds())
        assertEquals(ROWS, serverCounts().values.sum(), "each row once on the server")
    }

    @Test
    fun restoringOntoTheDeviceThatMadeTheFileChangesNothing() = runBlocking {
        val source = source()
        val zip = source.export()
        val before = source.dump()
        val files = source.files.files.keys.toSet()

        assertEquals(allKept, source.restore(zip))
        assertEquals(before, source.dump())
        assertEquals(files, source.files.files.keys)
    }

    @Test
    fun rowsTheServerAlreadyHasAreNotCreatedTwice() = runBlocking {
        val source = source()
        val zip = source.export()
        assertEquals(0, source.queue.send(A))
        val sent = serverCounts()
        val writes = server.received.size

        val fresh = fresh() // never pulled
        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 2, added = ROWS, kept = 0, photosWithoutFile = 0), fresh.restore(zip))
        assertEquals(0, fresh.queue.send(A))
        assertEquals(ROWS, server.received.size - writes, "each restored row went once")
        assertEquals(listOf("0"), fresh.query("SELECT COUNT(*) FROM sync_queue"), "nothing left, in conflict or otherwise")
        assertEquals(sent, serverCounts(), "each row once on the server")
        assertEquals(idsOf(zip), serverIds())
    }

    @Test
    fun afterAPullOnlyWhatTheServerLacksIsAdded() = runBlocking {
        val source = source { assertEquals(0, it.queue.send(A), "only 몬스테라 and its records reach the server") }
        val zip = source.export()
        val fresh = fresh()
        assertEquals(12, checkNotNull(fresh.queue.pull(A)).written)
        val pulled = fresh.query("SELECT table_name, local_id, server_id, server_version FROM sync_rows")
        assertEquals(12, pulled.count { !it.endsWith(" null") })

        assertEquals(RestoreOutcome.Restored(plants = 2, photos = 0, added = 5, kept = 12, photosWithoutFile = 0), fresh.restore(zip))
        val after = fresh.query("SELECT table_name, local_id, server_id, server_version FROM sync_rows")
        assertTrue(after.containsAll(pulled), "the pulled rows keep their server versions")
        assertEquals(17, after.size)
        assertEquals(listOf("몬스테라", "올리브나무", "아레카야자"), fresh.names())
        assertEquals(listOf("1 몬스테라", "2 올리브나무", "3 아레카야자"), fresh.query("SELECT id, name FROM plants ORDER BY id"))
        assertEquals(5, fresh.db.syncDao().countRows(A))

        assertEquals(0, fresh.queue.send(A))
        assertEquals(idsOf(zip), serverIds())
        assertEquals(ROWS, serverCounts().values.sum())
    }

    @Test
    fun anotherAccountsFileWritesNothing() = runBlocking {
        val zip = source().export()
        val fresh = Device(2)
        AccountPartitions(fresh.db).signedIn(B)
        PlantRepository(fresh.db).add("스투키")
        val before = fresh.dump()

        assertEquals(RestoreOutcome.Refused(RestoreRefusal.OTHER_ACCOUNT), fresh.restore(zip, userId = B))
        assertEquals(before, fresh.dump())
        assertTrue(fresh.files.files.isEmpty())
    }

    @Test
    fun aDamagedOrChangedFileWritesNothing() = runBlocking {
        val zip = source().export()
        val entries = entriesOf(zip)
        val photo = entries[1].first
        assertTrue(photo.startsWith("photos/"))
        val directory = directoryStartOf(zip)
        assertEquals(entries.map { it.first }, entriesOf(zip.copyOf(directory)).map { it.first }, "read front to back, every entry is still there")
        val cases = mapOf(
            "the end record cut off" to zip.copyOf(zip.size - 22),
            "the directory and the end record cut off" to zip.copyOf(directory),
            "the last byte cut off" to zip.copyOf(zip.size - 1),
            "a directory byte changed" to zip.withOneByteChanged(directory),
            "a photo byte changed" to rebuilt(zip, photo) { it.withOneByteChanged() },
            "a data.json byte changed" to rebuilt(zip, "data.json") { it.withOneByteChanged() },
            "an extra entry" to zipOf(entries.dropLast(1) + ("photos/extra.png" to png) + entries.last()),
            "no manifest" to zipOf(entries.filter { it.first != "manifest.json" }),
            "a ZIP with no entries" to byteArrayOf(0x50, 0x4b, 0x05, 0x06) + ByteArray(18),
            "cut in half" to zip.copyOf(zip.size / 2),
            "not a ZIP" to "leafdam".encodeToByteArray(),
            "an empty file" to ByteArray(0),
        )
        val fresh = fresh()
        val before = fresh.dump()
        for ((case, bytes) in cases) {
            assertEquals(RestoreOutcome.Refused(RestoreRefusal.DAMAGED), fresh.restore(bytes), case)
            assertEquals(before, fresh.dump(), case)
            assertTrue(fresh.files.files.isEmpty(), case)
        }
    }

    /**
     * No hash covers the manifest itself, only the ZIP's own checksum of the entry. The entries are
     * stored uncompressed here, so one character of the manifest's `created_at` can be changed in the
     * file and the manifest still reads the same to every other check.
     */
    @Test
    fun aManifestThatDiffersFromItsZipChecksumWritesNothing() = runBlocking {
        val stored = zipOf(entriesOf(source().export()), compressed = false)
        val createdAt = stored.toString(Charsets.ISO_8859_1).lastIndexOf("\"created_at\"")
        val second = stored.toString(Charsets.ISO_8859_1).indexOf("Z\"", createdAt) - 1
        assertEquals('0'.code.toByte(), stored[second])
        val changed = stored.copyOf().also { it[second] = '1'.code.toByte() }
        val fresh = fresh()
        val before = fresh.dump()

        assertEquals(RestoreOutcome.Refused(RestoreRefusal.DAMAGED), fresh.restore(changed))
        assertEquals(before, fresh.dump())
        assertTrue(fresh.files.files.isEmpty())
        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 2, added = ROWS, kept = 0, photosWithoutFile = 0), fresh.restore(stored))
    }

    @Test
    fun anotherFormatVersionWritesNothing() = runBlocking {
        val zip = source().export()
        val version2 = rebuilt(zip, "manifest.json") { bytes ->
            val manifest = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            JsonObject(manifest + ("format_version" to JsonPrimitive(2))).toString().encodeToByteArray()
        }
        val fresh = fresh()
        val before = fresh.dump()

        assertEquals(RestoreOutcome.Refused(RestoreRefusal.UNSUPPORTED_VERSION), fresh.restore(version2))
        assertEquals(before, fresh.dump())
        assertTrue(fresh.files.files.isEmpty())
    }

    @Test
    fun aPhotoListedWithoutAFileIsLeftOutAndNotQueued() = runBlocking {
        val source = source()
        assertTrue(source.files.delete("p-a2"))
        val zip = source.export()
        val fresh = fresh()

        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 1, added = ROWS - 1, kept = 0, photosWithoutFile = 1), fresh.restore(zip))
        val photo2 = source.serverId("growth_photos", "p-a2")
        val record = fresh.localId("growth_records", source.serverId("growth_records", "g-a2"))
        assertNotNull(record, "its growth record is restored")
        assertEquals(listOf("0"), fresh.query("SELECT COUNT(*) FROM growth_photos WHERE record_id = '$record'"))
        assertNull(fresh.localId("growth_photos", photo2))
        assertEquals(listOf("1"), fresh.query("SELECT COUNT(*) FROM sync_queue WHERE table_name = 'growth_photos'"), "only the photo with a file")
        assertEquals(setOf(source.serverId("growth_photos", "p-a1")), fresh.files.files.keys)
    }

    @Test
    fun aSourceThatCannotBeReadOrAPhotoThatCannotBeStoredWritesNothingAndLeavesNoFile() = runBlocking {
        val zip = source().export()
        val fresh = fresh()
        val before = fresh.dump()

        var opens = 0
        assertEquals(RestoreOutcome.Refused(RestoreRefusal.FAILED), restoreAccountExport(fresh.db, fresh.files, A, scratch) { opens++; null })
        assertEquals(1, opens)

        val half = ByteArrayInputStream(zip, 0, zip.size / 2)
        val breaksOff = object : InputStream() {
            override fun read(): Int = half.read().also { if (it < 0) throw IOException("the source is gone") }
        }
        assertEquals(RestoreOutcome.Refused(RestoreRefusal.FAILED), restoreAccountExport(fresh.db, fresh.files, A, scratch) { breaksOff })
        assertEquals(-1, half.read(), "it was read until it broke off")

        opens = 0
        val noFolder = File(scratch, "missing")
        assertEquals(RestoreOutcome.Refused(RestoreRefusal.FAILED), restoreAccountExport(fresh.db, fresh.files, A, noFolder) { opens++; ByteArrayInputStream(zip) })
        assertEquals(0, opens)
        assertEquals(before, fresh.dump())
        assertTrue(fresh.files.files.isEmpty())

        // The device cannot store the second photo.
        val stored = mutableListOf<String>()
        val full = object : PhotoFiles by fresh.files {
            override suspend fun store(photoId: String, bytes: ByteArray): Boolean {
                stored += photoId
                return stored.size == 1 && fresh.files.store(photoId, bytes)
            }
        }
        assertEquals(RestoreOutcome.Refused(RestoreRefusal.FAILED), fresh.restore(zip, photos = full))
        assertEquals(2, stored.size)
        assertEquals(before, fresh.dump())
        assertTrue(fresh.files.files.isEmpty())

        opens = 0
        assertIs<RestoreOutcome.Restored>(restoreAccountExport(fresh.db, fresh.files, A, scratch) { opens++; ByteArrayInputStream(zip) })
        assertEquals(1, opens, "the source is opened once")
    }

    @Test
    fun guestAndOtherAccountRowsStayAndRestoredPlantsAreTheAccountsWhateverIsShown() = runBlocking {
        val zip = source().export()
        val device = Device(2)
        val partitions = AccountPartitions(device.db)
        partitions.signedIn(B)
        val stucky = PlantRepository(device.db).add("스투키")
        WateringScheduleRepository(device.db).save(WateringSchedule(stucky.id, 7, due))
        partitions.show(Partition.Guest)
        PlantRepository(device.db).add("고무나무")
        val before = device.dump()

        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 2, added = ROWS, kept = 0, photosWithoutFile = 0), device.restore(zip))
        assertTrue(device.dump().containsAll(before), "every row that was here is as it was")
        assertEquals(
            listOf("스투키 user-b", "고무나무 null", "몬스테라 user-a", "올리브나무 user-a", "아레카야자 user-a"),
            device.query("SELECT name, user_id FROM plants ORDER BY id"),
        )
        assertEquals(Partition.Guest, partitions.active())
        assertEquals(listOf("고무나무"), device.names(), "the guest partition still shows only its own plant")
        assertEquals(ROWS, device.db.syncDao().countRows(A))
    }

    /** Every row the server keeps is live. */
    private fun allLive(): Boolean = TABLES.all { table -> server.rowsOf(table).all { it.text("deleted_at") == null } }

    /**
     * The source sends everything, another device renames 몬스테라 on the server, and a fresh device
     * that never pulled restores the export and sends: the server answers each restored row (sent with
     * no version) with what it has. Rows it has with the same values settle; the renamed plant is an
     * edit conflict (CF-1) that waits for the user's [choice].
     */
    private suspend fun serverRenamedSinceTheExport(choice: ConflictChoice) {
        val source = source()
        val zip = source.export()
        assertEquals(0, source.queue.send(A))
        val monstera = source.serverId("plants", "1")
        server.changeElsewhere("plants", monstera, "name", "몬스테라 델리시오사")

        val fresh = fresh()
        assertEquals(RestoreOutcome.Restored(plants = 3, photos = 2, added = ROWS, kept = 0, photosWithoutFile = 0), fresh.restore(zip))
        val plant = checkNotNull(fresh.localId("plants", monstera)).toLong()
        assertEquals(1, fresh.queue.send(A), "exactly one row waits: ${fresh.queueRows()}")
        assertEquals(listOf("plants upsert conflict"), fresh.query("SELECT table_name, op, state FROM sync_queue"))
        val conflict = SyncConflicts(fresh.db).forPlant(plant).single()
        assertEquals(RecordValues.PlantValues("몬스테라", "거실"), conflict.mine)
        assertEquals(RecordValues.PlantValues("몬스테라 델리시오사", "거실"), conflict.theirs)
        assertEquals(emptyList(), DeleteConflicts(fresh.db).forPlant(plant))

        assertTrue(SyncConflicts(fresh.db).resolve(conflict, choice))
        assertEquals(0, fresh.queue.send(A), "nothing left after the pick: ${fresh.queueRows()}")
        assertEquals(listOf("0"), fresh.query("SELECT COUNT(*) FROM sync_queue"))
        val name = if (choice == ConflictChoice.THEIRS) "몬스테라 델리시오사" else "몬스테라"
        assertEquals(listOf(name, "올리브나무", "아레카야자"), fresh.names())
        assertEquals(name, serverRow("plants", monstera).text("name"))
        assertEquals(idsOf(zip), serverIds(), "every row of the file under its own id, once")
        assertEquals(ROWS, serverCounts().values.sum())
        assertTrue(allLive())
    }

    @Test
    fun aRowChangedOnTheServerSinceTheExportWaitsForTheUsersPick() = runBlocking { serverRenamedSinceTheExport(ConflictChoice.THEIRS) }

    @Test
    fun keepingTheFilesValueOfARowChangedOnTheServerSendsItOnTheServersVersion() = runBlocking { serverRenamedSinceTheExport(ConflictChoice.MINE) }

    @Test
    fun aGrowthNoteChangedOnTheServerSinceTheExportDoesNotHoldBackItsPhoto() = runBlocking {
        val source = source()
        val zip = source.export()
        assertEquals(0, source.queue.send(A))
        val note = source.serverId("growth_records", "g-a1")
        server.changeElsewhere("growth_records", note, "memo", "새 잎 두 장")

        val fresh = fresh()
        assertIs<RestoreOutcome.Restored>(fresh.restore(zip))
        assertEquals(1, fresh.queue.send(A), "only the note waits, its photo went: ${fresh.queueRows()}")
        assertEquals(listOf("growth_records upsert conflict"), fresh.query("SELECT table_name, op, state FROM sync_queue"))
        val plant = checkNotNull(fresh.localId("plants", source.serverId("plants", "1"))).toLong()
        val conflict = SyncConflicts(fresh.db).forPlant(plant).single()
        assertEquals(RecordValues.GrowthValues(due, "새 잎"), conflict.mine)
        assertEquals(RecordValues.GrowthValues(due, "새 잎 두 장"), conflict.theirs)

        assertTrue(SyncConflicts(fresh.db).resolve(conflict, ConflictChoice.THEIRS))
        assertEquals(0, fresh.queue.send(A))
        assertEquals(listOf("새 잎 두 장"), fresh.query("SELECT memo FROM growth_records WHERE id = '${fresh.localId("growth_records", note)}'"))
        assertEquals(idsOf(zip), serverIds(), "every row of the file under its own id, once")
        assertEquals(ROWS, serverCounts().values.sum())
    }

    /**
     * The source sends everything, another device deletes 몬스테라 with everything under it, and a
     * fresh device pulls (the two other plants), restores and sends: the restored plant meets the
     * tombstone (CF-3) and waits for the user's [choice].
     */
    private suspend fun serverDeletedSinceTheExport(choice: DeleteChoice) {
        val source = source()
        val zip = source.export()
        assertEquals(0, source.queue.send(A))
        val monstera = source.serverId("plants", "1")
        server.deletePlantElsewhere(monstera)

        val fresh = fresh()
        assertEquals(5, checkNotNull(fresh.queue.pull(A)).written, "올리브나무 with its schedule, watering and note, and 아레카야자")
        assertEquals(listOf("올리브나무", "아레카야자"), fresh.names())
        assertEquals(RestoreOutcome.Restored(plants = 1, photos = 2, added = 12, kept = 5, photosWithoutFile = 0), fresh.restore(zip))
        val plant = checkNotNull(fresh.localId("plants", monstera)).toLong()
        val photos = listOf("p-a1", "p-a2").map { source.serverId("growth_photos", it) }
        assertEquals(photos.toSet(), fresh.files.files.keys)
        assertEquals(12, fresh.queue.send(A), "the plant and the 11 rows under it: ${fresh.queueRows()}")
        assertEquals(1, fresh.query("SELECT state FROM sync_queue").count { it == SyncState.CONFLICT.stored }, "${fresh.queueRows()}")

        val deletes = DeleteConflicts(fresh.db)
        val conflict = deletes.forPlant(plant).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
        assertEquals("몬스테라", conflict.plantName)
        assertEquals(emptyList(), SyncConflicts(fresh.db).forPlant(plant))

        val dropped = assertNotNull(deletes.resolve(conflict, choice))
        if (choice == DeleteChoice.KEEP) {
            // 되살리기: the plant goes on its tombstone's version and comes back with what was deleted with it.
            assertEquals(emptyList(), dropped)
            assertEquals(0, fresh.sendUntilSettled(), "every row settles by itself: ${fresh.queueRows()}")
            assertEquals("몬스테라", serverRow("plants", monstera).text("name"))
            assertEquals(idsOf(zip), serverIds(), "every row of the file under its own id, once")
            assertEquals(ROWS, serverCounts().values.sum())
            assertTrue(allLive(), "every row of the file is live on the server")
            assertEquals(listOf("올리브나무", "아레카야자", "몬스테라"), fresh.names())
            assertEquals(photos.toSet(), fresh.files.files.keys)
        } else {
            // 삭제 유지: the plant and everything under it leave this device; nothing is sent.
            val writes = server.received.size
            assertEquals(photos.toSet(), dropped.toSet(), "the caller deletes the restored photos' files")
            assertEquals(0, fresh.queue.send(A))
            assertEquals(writes, server.received.size)
            assertEquals(listOf("올리브나무", "아레카야자"), fresh.names())
            assertEquals(listOf("0"), fresh.query("SELECT COUNT(*) FROM sync_rows WHERE server_id = '$monstera'"))
            assertEquals(5, fresh.query("SELECT local_id FROM sync_rows").size, "only the pulled rows are known")
            assertEquals(listOf("0 0 0"), fresh.query("SELECT (SELECT COUNT(*) FROM growth_photos), (SELECT COUNT(*) FROM care_completions), (SELECT COUNT(*) FROM sync_queue)"))
            assertEquals(idsOf(zip), serverIds())
            val underMonstera = TABLES.flatMap { server.rowsOf(it) }.filter { row ->
                row.text("id") == monstera || row.text("plant_id") == monstera || row.text("id") in photos
            }
            assertEquals(12, underMonstera.size)
            assertTrue(underMonstera.all { it.text("deleted_at") != null }, "the server keeps the tombstones")
        }
    }

    @Test
    fun aPlantDeletedOnTheServerSinceTheExportComesBackOnlyWhenTheUserSaysSo() = runBlocking { serverDeletedSinceTheExport(DeleteChoice.KEEP) }

    @Test
    fun keepingTheDeletionOfAPlantDeletedOnTheServerSinceTheExportTakesItOffThisDevice() = runBlocking {
        serverDeletedSinceTheExport(DeleteChoice.DELETE)
    }
}
