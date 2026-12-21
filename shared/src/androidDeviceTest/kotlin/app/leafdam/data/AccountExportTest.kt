package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The account export against the real Room file (docs/export-format.md): one device with a guest
 * plant, account A's "몬스테라" with every kind of record and account B's "스투키". Only A's rows
 * and photo file go into A's ZIP, the manifest's hashes match its entries, and exporting changes
 * nothing.
 */
class AccountExportTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("account-export-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()

    /** 2027-01-12 08:00 in Seoul. */
    private val morning = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val hour = 3_600_000L
    private val minute = 60_000L

    private val pngA = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4)
    private val pngB = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 9, 8, 7, 6, 5)

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    /** What the device holds: A's and B's plants (A first) with photo `p-b`'s file, and a guest plant made after both. */
    private class Device(val db: LeafdamDatabase, val files: MemoryPhotoFiles, val monstera: Plant, val stucky: Plant)

    private suspend fun device(): Device {
        val db = open()
        val files = MemoryPhotoFiles()
        val partitions = AccountPartitions(db)

        partitions.signedIn("user-a")
        val monstera = PlantRepository(db).add("몬스테라", "거실")
        WateringScheduleRepository(db).save(WateringSchedule(monstera.id, 3, due))
        val watering = WateringRepository(db)
        assertIs<CloseResult.Closed>(watering.close(monstera.id, due, COMPLETED, "w-a1", morning, seoul))
        assertIs<EditResult.Done>(watering.cancel("w-a1", morning + hour))
        assertIs<CloseResult.Closed>(watering.close(monstera.id, due, COMPLETED, "w-a2", morning + 2 * hour, seoul))
        val care = CareRepository(db)
        care.saveSchedule(CareSchedule(monstera.id, CareType.FERTILIZING, 30, due))
        assertIs<CareCloseResult.Closed>(care.complete(monstera.id, CareType.FERTILIZING, due, "c-a", morning, seoul))
        care.saveSchedule(CareSchedule(monstera.id, CareType.REPOTTING, 365, due))
        val growth = GrowthRepository(db)
        val shown = GrowthPhoto("p-a1", "content://media/external/images/media/1", "image/png", pngA.size.toLong(), morning)
        assertIs<GrowthSaveResult.Saved>(growth.save("g-a1", monstera.id, due, "새 잎", shown, morning))
        assertTrue(files.store("p-a1", pngA))
        val missing = GrowthPhoto("p-a2", "content://media/external/images/media/2", "image/jpeg", 5, morning + minute)
        assertIs<GrowthSaveResult.Saved>(growth.save("g-a2", monstera.id, due, "", missing, morning + minute))

        partitions.show(Partition.Guest)
        partitions.signedIn("user-b")
        val stucky = PlantRepository(db).add("스투키")
        WateringScheduleRepository(db).save(WateringSchedule(stucky.id, 7, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(stucky.id, due, COMPLETED, "w-b", morning, seoul))
        val photoB = GrowthPhoto("p-b", "content://media/external/images/media/3", "image/png", pngB.size.toLong(), morning)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-b", stucky.id, due, "스투키 새 순", photoB, morning))
        assertTrue(files.store("p-b", pngB))

        // Made after both accounts, so no sign-in took it over (AB-1).
        partitions.show(Partition.Guest)
        PlantRepository(db).add("고무나무")
        return Device(db, files, monstera, stucky)
    }

    private suspend fun LeafdamDatabase.serverId(table: String, localId: String): String =
        checkNotNull(syncDao().row(table, localId)) { "$table $localId has no server id" }.serverId

    private suspend fun export(device: Device, userId: String): Pair<ExportOutcome, ByteArray> {
        val out = ByteArrayOutputStream()
        val outcome = writeAccountExport(device.db, device.files, userId, morning, out)
        return outcome to out.toByteArray()
    }

    /** The ZIP's entries in order, by name. */
    private fun entries(zip: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(ByteArrayInputStream(zip)).use { input ->
        buildList {
            while (true) {
                val entry = input.nextEntry ?: break
                add(entry.name to input.readBytes())
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun ByteArray.holds(part: ByteArray): Boolean = (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    private fun ByteArray.holds(text: String): Boolean = holds(text.encodeToByteArray())

    @Test
    fun anExportHoldsOnlyTheAccountsOwnRowsAndPhotos() = runBlocking {
        val device = device()
        val db = device.db
        val (outcome, zip) = export(device, "user-a")
        assertEquals(ExportOutcome.Saved(plants = 1, photos = 1, missingPhotos = 1), outcome)

        val plant = db.serverId("plants", "${device.monstera.id}")
        val photo1 = db.serverId("growth_photos", "p-a1")
        val photo2 = db.serverId("growth_photos", "p-a2")
        val entries = entries(zip)
        assertEquals(listOf("data.json", "photos/$photo1.png", "manifest.json"), entries.map { it.first })
        assertContentEquals(pngA, entries[1].second)

        fun schedule(interval: Int, nextDue: String) = buildJsonObject {
            put("id", plant)
            put("plant_id", plant)
            put("interval_days", interval)
            put("next_due_on", nextDue)
        }
        val expected = buildJsonObject {
            put("plants", buildJsonArray { add(buildJsonObject { put("id", plant); put("name", "몬스테라"); put("location", "거실") }) })
            put("watering_schedules", JsonArray(listOf(schedule(3, "2027-01-15"))))
            put("fertilizing_schedules", JsonArray(listOf(schedule(30, "2027-02-11"))))
            put("repotting_schedules", JsonArray(listOf(schedule(365, "2027-01-12"))))
            put(
                "care_events",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", db.serverId("care_events", "w-a1"))
                            put("plant_id", plant)
                            put("kind", "completed")
                            put("occurred_at", "2027-01-11T23:00:00Z")
                            put("recorded_on", "2027-01-12")
                            put("recorded_zone_id", "Asia/Seoul")
                            put("closed_due_on", "2027-01-12")
                            put("due_after_on", "2027-01-15")
                            put("canceled_at", "2027-01-12T00:00:00Z")
                            put("corrected_at", JsonNull)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", db.serverId("care_events", "w-a2"))
                            put("plant_id", plant)
                            put("kind", "completed")
                            put("occurred_at", "2027-01-12T01:00:00Z")
                            put("recorded_on", "2027-01-12")
                            put("recorded_zone_id", "Asia/Seoul")
                            put("closed_due_on", "2027-01-12")
                            put("due_after_on", "2027-01-15")
                            put("canceled_at", JsonNull)
                            put("corrected_at", JsonNull)
                        },
                    )
                },
            )
            put(
                "care_completions",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", db.serverId("care_completions", "c-a"))
                            put("plant_id", plant)
                            put("care_type", "fertilizing")
                            put("occurred_at", "2027-01-11T23:00:00Z")
                            put("recorded_on", "2027-01-12")
                            put("recorded_zone_id", "Asia/Seoul")
                            put("closed_due_on", "2027-01-12")
                            put("due_after_on", "2027-02-11")
                            put("canceled_at", JsonNull)
                        },
                    )
                },
            )
            put(
                "growth_records",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", db.serverId("growth_records", "g-a1"))
                            put("plant_id", plant)
                            put("record_date", "2027-01-12")
                            put("memo", "새 잎")
                            put("client_created_at", "2027-01-11T23:00:00Z")
                            put("client_updated_at", JsonNull)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", db.serverId("growth_records", "g-a2"))
                            put("plant_id", plant)
                            put("record_date", "2027-01-12")
                            put("memo", "")
                            put("client_created_at", "2027-01-11T23:01:00Z")
                            put("client_updated_at", JsonNull)
                        },
                    )
                },
            )
            put(
                "growth_photos",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", photo1)
                            put("record_id", db.serverId("growth_records", "g-a1"))
                            put("mime_type", "image/png")
                            put("byte_size", pngA.size)
                            put("client_added_at", "2027-01-11T23:00:00Z")
                            put("file", "photos/$photo1.png")
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", photo2)
                            put("record_id", db.serverId("growth_records", "g-a2"))
                            put("mime_type", "image/jpeg")
                            put("byte_size", 5)
                            put("client_added_at", "2027-01-11T23:01:00Z")
                            put("file", JsonNull)
                        },
                    )
                },
            )
        }
        assertEquals(expected, Json.parseToJsonElement(entries[0].second.decodeToString()))

        val stucky = device.stucky.id.toString()
        // Nothing of B or the guest plant, and not even A's raw user id.
        val foreign = listOf(
            "스투키", "고무나무", "user-b", "user-a",
            db.serverId("plants", stucky), db.serverId("care_events", "w-b"),
            db.serverId("growth_records", "g-b"), db.serverId("growth_photos", "p-b"),
        )
        for ((name, bytes) in entries) {
            foreign.forEach { assertFalse(bytes.holds(it), "$name holds '$it'") }
            assertFalse(bytes.holds(pngB), "$name holds B's photo")
        }
        db.close()
    }

    @Test
    fun theManifestHashesMatchTheEntries() = runBlocking {
        val device = device()
        val (_, zip) = export(device, "user-a")
        val entries = entries(zip)
        val manifest = Json.parseToJsonElement(entries.single { it.first == "manifest.json" }.second.decodeToString()).jsonObject

        assertEquals("leafdam-export", manifest.getValue("format").jsonPrimitive.content)
        assertEquals(1, manifest.getValue("format_version").jsonPrimitive.int)
        assertEquals("2027-01-11T23:00:00Z", manifest.getValue("created_at").jsonPrimitive.content)
        val accountHash = manifest.getValue("account_hash").jsonPrimitive.content
        assertEquals(sha256("leafdam-account:user-a".encodeToByteArray()), accountHash)
        assertNotEquals(sha256("leafdam-account:user-b".encodeToByteArray()), accountHash)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".encodeToByteArray()))

        val files = manifest.getValue("files").jsonArray.map { it.jsonObject }
        assertEquals(entries.map { it.first } - "manifest.json", files.map { it.getValue("path").jsonPrimitive.content })
        val byName = entries.toMap()
        for (file in files) {
            val bytes = byName.getValue(file.getValue("path").jsonPrimitive.content)
            assertEquals(sha256(bytes), file.getValue("sha256").jsonPrimitive.content)
            assertEquals(bytes.size.toLong(), file.getValue("byte_size").jsonPrimitive.long)
        }
        device.db.close()
    }

    @Test
    fun exportingTwiceGivesTheSameBytesAndChangesNothing() = runBlocking {
        val device = device()
        val db = device.db
        val partitions = AccountPartitions(db)
        partitions.show(Partition.Account("user-a"))
        suspend fun seen(): List<Any?> {
            val id = device.monstera.id
            return listOf(
                PlantRepository(db).getAll(), WateringScheduleRepository(db).getAll(), CareRepository(db).schedules(),
                WateringRepository(db).historyFor(id), CareRepository(db).historyFor(id), GrowthRepository(db).recordsFor(id),
            )
        }
        val before = seen()
        val unsent = db.syncDao().countRows("user-a")

        val (first, firstZip) = export(device, "user-a")
        val (second, secondZip) = export(device, "user-a")
        assertEquals(first, second)
        assertContentEquals(firstZip, secondZip)
        assertEquals(before, seen())
        assertEquals(unsent, db.syncDao().countRows("user-a"))
        assertEquals(Partition.Account("user-a"), partitions.active())
        db.close()
    }

    @Test
    fun aTargetThatCannotBeWrittenFails() = runBlocking {
        val device = device()
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw IOException("no space left")

            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("no space left")
        }
        assertEquals(ExportOutcome.Failed, writeAccountExport(device.db, device.files, "user-a", morning, broken))
        device.db.close()
    }

    @Test
    fun anAccountWithNoPlantsExportsEmptyArrays() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn("user-c")
        val out = ByteArrayOutputStream()
        assertEquals(ExportOutcome.Saved(0, 0, 0), writeAccountExport(db, MemoryPhotoFiles(), "user-c", morning, out))

        val entries = entries(out.toByteArray())
        assertEquals(listOf("data.json", "manifest.json"), entries.map { it.first })
        val tables = listOf(
            "plants", "watering_schedules", "fertilizing_schedules", "repotting_schedules",
            "care_events", "care_completions", "growth_records", "growth_photos",
        )
        val empty = JsonObject(tables.associateWith { JsonArray(emptyList()) })
        assertEquals(empty, Json.parseToJsonElement(entries[0].second.decodeToString()))
        val files = Json.parseToJsonElement(entries[1].second.decodeToString()).jsonObject.getValue("files").jsonArray
        assertEquals(listOf("data.json"), files.map { it.jsonObject.getValue("path").jsonPrimitive.content })
        assertEquals(sha256(entries[0].second), files.single().jsonObject.getValue("sha256").jsonPrimitive.content)
        db.close()
    }
}
