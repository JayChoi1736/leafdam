package app.leafdam.data

import android.content.Context
import android.system.Os
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AccountState
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.followAccounts
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Account partitions against the real Room file (docs/account-partition.md): one device, account
 * A with "몬스테라" and account B with "스투키" (account-data-boundary ACC-05), and records made
 * before any sign-in (AB-1).
 */
class AccountPartitionsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("account-partitions-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()

    /** 2027-01-12 08:00 in Seoul. */
    private val morning = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    /** Everything one account sees, read through the repositories the screens use. */
    private data class Seen(
        val plants: List<Plant>,
        val schedules: List<WateringSchedule>,
        val history: Map<Long, List<String>>,
        val growth: Map<Long, List<String>>,
    )

    /** What the active partition shows, plus what it shows for [probeIds] it should not know about. */
    private suspend fun seen(db: LeafdamDatabase, vararg probeIds: Long): Seen {
        val plants = PlantRepository(db).getAll()
        val ids = (plants.map { it.id } + probeIds.toList()).distinct()
        return Seen(
            plants,
            WateringScheduleRepository(db).getAll(),
            ids.associateWith { id -> WateringRepository(db).historyFor(id).map { it.id } }.filterValues { it.isNotEmpty() },
            ids.associateWith { id -> GrowthRepository(db).recordsFor(id).map { it.id } }.filterValues { it.isNotEmpty() },
        )
    }

    /** A plant with a schedule, one closed watering and one growth record, in the active partition. */
    private suspend fun plantWithHistory(db: LeafdamDatabase, name: String, tag: String): Plant {
        val plant = PlantRepository(db).add(name, "거실")
        WateringScheduleRepository(db).save(WateringSchedule(plant.id, 3, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(plant.id, due, COMPLETED, "w-$tag", morning, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-$tag", plant.id, due, "$name 새 잎", null, morning))
        return plant
    }

    @Test
    fun eachAccountSeesOnlyItsOwnPlantsScheduleHistoryAndGrowthRecords() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        partitions.signedIn("user-a")
        val monstera = plantWithHistory(db, "몬스테라", "a")
        val seenByA = seen(db)
        assertEquals(listOf("몬스테라"), seenByA.plants.map { it.name })
        assertEquals(mapOf(monstera.id to listOf("w-a")), seenByA.history)
        assertEquals(mapOf(monstera.id to listOf("g-a")), seenByA.growth)

        // A signs out: nothing of A is visible, not even by id.
        partitions.show(Partition.Guest)
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, monstera.id))
        assertNull(PlantRepository(db).get(monstera.id))

        partitions.signedIn("user-b")
        val stucky = plantWithHistory(db, "스투키", "b")
        val seenByB = seen(db, monstera.id)
        assertEquals(listOf(Plant(stucky.id, "스투키", "거실")), seenByB.plants)
        assertEquals(listOf(stucky.id), seenByB.schedules.map { it.plantId })
        assertEquals(mapOf(stucky.id to listOf("w-b")), seenByB.history)
        assertEquals(mapOf(stucky.id to listOf("g-b")), seenByB.growth)
        assertNull(WateringRepository(db).editableEvent(monstera.id))
        assertNull(GrowthRepository(db).get(monstera.id, "g-a"))

        // Back to A: A's records are all there, unchanged, and B's are not.
        partitions.signedIn("user-a")
        assertEquals(seenByA, seen(db, stucky.id))
        assertEquals("w-a", WateringRepository(db).editableEvent(monstera.id)?.id)
        db.close()

        // The partition is kept in the file: a restart opens on A again.
        val reopened = open()
        assertEquals(Partition.Account("user-a"), AccountPartitions(reopened).active())
        assertEquals(seenByA, seen(reopened, stucky.id))
        reopened.close()
    }

    @Test
    fun anAccountCannotChangeOrAddToAnotherAccountsRecords() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        partitions.signedIn("user-a")
        val monstera = plantWithHistory(db, "몬스테라", "a")
        val before = seen(db)

        partitions.signedIn("user-b")
        val plants = PlantRepository(db)
        val watering = WateringRepository(db)
        assertFailsWith<IllegalStateException> { plants.update(monstera.copy(name = "B가 바꾼 이름")) }
        assertFailsWith<IllegalStateException> { WateringScheduleRepository(db).save(WateringSchedule(monstera.id, 1, due)) }
        val anotherDay = morning + 3 * 86_400_000L
        assertEquals(CloseResult.NoSchedule, watering.close(monstera.id, due + 3, COMPLETED, "w-b-on-a", anotherDay, seoul))
        assertFailsWith<IllegalStateException> {
            watering.record(WateringEvent("w-b-raw", monstera.id, COMPLETED, morning, RecordedDate.Fixed(due, "Asia/Seoul")))
        }
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.cancel("w-a", anotherDay))
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.correct("w-a", WateringEventKind.SKIPPED, anotherDay))
        assertFailsWith<IllegalStateException> { GrowthRepository(db).save("g-b-on-a", monstera.id, due, "B의 메모", null, morning) }
        // Editing A's growth record by its id from B fails too; it is A's plant.
        assertFailsWith<IllegalStateException> { GrowthRepository(db).save("g-a", monstera.id, due, "B가 고친 메모", null, morning) }

        partitions.signedIn("user-a")
        assertEquals(before, seen(db))
        assertEquals("몬스테라 새 잎", GrowthRepository(db).get(monstera.id, "g-a")?.memo)
        db.close()
    }

    @Test
    fun recordsMadeWithoutAnAccountGoToTheAccountThatSignsInNext() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        assertEquals(Partition.Guest, partitions.active(), "a new install starts without an account")
        val guestPlant = plantWithHistory(db, "고무나무", "guest")
        val beforeSignIn = seen(db)

        assertEquals(1, partitions.signedIn("user-a"))
        assertEquals(beforeSignIn, seen(db), "A sees what was made before signing in, unchanged")
        assertEquals(0, partitions.signedIn("user-a"), "signing in again moves nothing")

        partitions.show(Partition.Guest)
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, guestPlant.id))
        assertEquals(0, partitions.signedIn("user-b"), "B gets nothing of what A took over")
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, guestPlant.id))

        // Made after B signed out, so it is B's to take when B signs in, not A's.
        partitions.show(Partition.Guest)
        PlantRepository(db).add("새 화분")
        assertEquals(1, partitions.signedIn("user-b"))
        assertEquals(listOf("새 화분"), PlantRepository(db).getAll().map { it.name })
        partitions.signedIn("user-a")
        assertEquals(listOf("고무나무"), PlantRepository(db).getAll().map { it.name })
        db.close()
    }

    @Test
    fun theAccountStateDecidesThePartition() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        PlantRepository(db).add("고무나무")
        val noFiles: suspend (String) -> Boolean = { error("no account was deleted, so no file goes: $it") }

        partitions.follow(AccountState.Loading, noFiles)
        assertEquals(Partition.Guest, partitions.active())

        // Waiting for A to sign in again shows A's records and takes over nothing.
        partitions.follow(AccountState.ReauthRequired(ReauthAccount("user-a", "a@example.com")), noFiles)
        assertEquals(Partition.Account("user-a"), partitions.active())
        assertEquals(emptyList(), PlantRepository(db).getAll())

        partitions.follow(AccountState.SignedIn("user-a", "a@example.com"), noFiles)
        assertEquals(listOf("고무나무"), PlantRepository(db).getAll().map { it.name })
        assertEquals(Partition.Account("user-a"), partitions.activeFlow().first())

        partitions.follow(AccountState.Loading, noFiles)
        assertEquals(Partition.Account("user-a"), partitions.active(), "loading keeps the last partition")

        partitions.follow(AccountState.SignedOut, noFiles)
        assertEquals(Partition.Guest, partitions.activeFlow().first())
        assertEquals(emptyList(), PlantRepository(db).getAll())
        db.close()
    }

    private suspend fun LeafdamDatabase.count(sql: String): Int = useReaderConnection { connection ->
        connection.usePrepared(sql) { it.step(); it.getLong(0).toInt() }
    }

    private suspend fun LeafdamDatabase.serverIds(): Set<Pair<String, String>> = useReaderConnection { connection ->
        connection.usePrepared("SELECT table_name, local_id FROM sync_rows") {
            buildSet { while (it.step()) add(it.getText(0) to it.getText(1)) }
        }
    }

    /** Rows of the local tables and the queue that belong to [userId]'s plants or changes. */
    private suspend fun LeafdamDatabase.rowsOf(userId: String): Map<String, Int> {
        val plants = "SELECT id FROM plants WHERE user_id = '$userId'"
        val records = "SELECT id FROM growth_records WHERE plant_id IN ($plants)"
        return mapOf(
            "plants" to count("SELECT COUNT(*) FROM plants WHERE user_id = '$userId'"),
            "schedules" to count("SELECT COUNT(*) FROM watering_schedules WHERE plant_id IN ($plants)"),
            "events" to count("SELECT COUNT(*) FROM watering_events WHERE plant_id IN ($plants)"),
            "growth" to count("SELECT COUNT(*) FROM growth_records WHERE plant_id IN ($plants)"),
            "photos" to count("SELECT COUNT(*) FROM growth_photos WHERE record_id IN ($records)"),
            "queue" to count("SELECT COUNT(*) FROM sync_queue WHERE user_id = '$userId'"),
        )
    }

    /**
     * TW-2, CF-6: an account the server deleted leaves this device entirely: its plants, schedules,
     * history, growth notes, photo metadata, unsent changes and server ids. Another account's and
     * guest records stay; removing again changes nothing.
     */
    @Test
    fun aDeletedAccountLeavesNothingBehindAndOthersStay() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        partitions.signedIn("user-b")
        plantWithHistory(db, "스투키", "b")
        val seenByB = seen(db)
        partitions.signedIn("user-a")
        val monstera = plantWithHistory(db, "몬스테라", "a")
        val photo = GrowthPhoto("p-a", "content://media/external/images/media/1", "image/png", 10, morning)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-a2", monstera.id, due, "사진", photo, morning))
        partitions.show(Partition.Guest)
        PlantRepository(db).add("게스트 화분")

        val before = db.rowsOf("user-a")
        assertEquals(mapOf("plants" to 1, "schedules" to 1, "events" to 1, "growth" to 2, "photos" to 1), before - "queue")
        assertTrue(before.getValue("queue") > 0, "A has changes waiting: $before")
        val ofA = setOf(
            "plants" to "${monstera.id}", "watering_schedules" to "${monstera.id}", "care_events" to "w-a",
            "growth_records" to "g-a", "growth_records" to "g-a2", "growth_photos" to "p-a",
        )
        val serverIds = db.serverIds()
        assertTrue(serverIds.containsAll(ofA), "A's rows have server ids: $serverIds")
        val bRows = db.rowsOf("user-b")

        // Each file goes while A's records still name it, so a removal stopped there can find it again.
        val files = mutableListOf<String>()
        assertTrue(
            partitions.removeAccount("user-a") { id ->
                assertEquals(1, db.rowsOf("user-a").getValue("photos"), "A's photo record is still there while its file goes")
                files += id
                true
            },
            "A is gone from this device",
        )
        assertEquals(listOf("p-a"), files, "the photo whose file goes too")
        assertEquals(mapOf("plants" to 0, "schedules" to 0, "events" to 0, "growth" to 0, "photos" to 0, "queue" to 0), db.rowsOf("user-a"))
        assertEquals(serverIds - ofA, db.serverIds(), "A's server ids are gone, B's stay")
        assertEquals(0, db.count("SELECT COUNT(*) FROM growth_photos"), "no photo metadata is left")
        assertEquals(bRows, db.rowsOf("user-b"))
        assertEquals(Partition.Guest, partitions.active())
        assertEquals(listOf("게스트 화분"), PlantRepository(db).getAll().map { it.name }, "guest records stay")
        partitions.removeAccount("user-a") { error("removing again finds no file: $it") }
        partitions.show(Partition.Account("user-b"))
        assertEquals(seenByB, seen(db, monstera.id))

        // The account state does the same while B is shown: B leaves too, and guest is shown.
        partitions.follow(AccountState.Deleted(ReauthAccount("user-b", "b@example.com"))) { error("B has no photo: $it") }
        assertEquals(Partition.Guest, partitions.active())
        assertEquals(listOf("게스트 화분"), PlantRepository(db).getAll().map { it.name })
        assertEquals(1, db.count("SELECT COUNT(*) FROM plants"))
        assertEquals(0, db.count("SELECT COUNT(*) FROM sync_queue"))
        assertEquals(0, db.count("SELECT COUNT(*) FROM sync_rows"))
        db.close()
    }

    /**
     * TW-2, ACC-08: the app stops (process killed) while a deleted account's photo files are being
     * deleted. After a restart the account is still deleted, the removal runs again and the rest
     * of its files go too; another account's photo file stays.
     */
    @Test
    fun aRemovalStoppedWhileDeletingPhotoFilesFinishesAfterARestart() = runBlocking {
        val dir = File(context.cacheDir, "account-partitions-test-photos")
        dir.deleteRecursively()
        val photos = AndroidGrowthPhotos(context, filesDir = dir, cacheDir = dir)
        val deleted = MutableStateFlow<AccountState>(AccountState.Deleted(ReauthAccount("user-a", "a@example.com")))
        try {
            val db = open()
            val partitions = AccountPartitions(db)
            partitions.signedIn("user-b")
            recordWithPhoto(db, photos, PlantRepository(db).add("스투키"), "b")
            partitions.signedIn("user-a")
            val monstera = PlantRepository(db).add("몬스테라")
            recordWithPhoto(db, photos, monstera, "a1")
            recordWithPhoto(db, photos, monstera, "a2")

            // The second of A's two files is never deleted: the app stops there.
            val reached = mutableListOf<String>()
            val stopped = CompletableDeferred<Unit>()
            val before = launch {
                followAccounts(deleted, partitions, UnsentChanges.None) { id ->
                    reached += id
                    if (reached.size == 2) {
                        stopped.complete(Unit)
                        awaitCancellation()
                    }
                    photos.delete(id)
                }
            }
            withTimeout(10_000) { stopped.await() }
            before.cancelAndJoin()
            assertEquals(setOf("p-a1", "p-a2"), reached.toSet())
            assertEquals(Partition.Guest, partitions.active(), "nothing of A is shown while it goes")
            assertEquals(1, listOf("p-a1", "p-a2").count { photos.has(it) }, "one of A's files is left when the app stops")
            db.close()

            // Restart: the account is still deleted, so the removal runs again on the same file.
            val reopened = open()
            val after = launch { followAccounts(deleted, AccountPartitions(reopened), UnsentChanges.None) { photos.delete(it) } }
            withTimeoutOrNull(10_000) {
                while (photos.has("p-a1") || photos.has("p-a2") || reopened.rowsOf("user-a").values.any { it > 0 }) delay(20)
            }
            after.cancelAndJoin()
            assertFalse(photos.has("p-a1"), "A's first photo file is gone")
            assertFalse(photos.has("p-a2"), "A's second photo file is gone after the restart")
            assertTrue(photos.has("p-b"), "B's photo file stays")
            assertEquals(mapOf("plants" to 0, "schedules" to 0, "events" to 0, "growth" to 0, "photos" to 0, "queue" to 0), reopened.rowsOf("user-a"))
            assertEquals(1, reopened.rowsOf("user-b").getValue("photos"), "B's photo record stays")
            reopened.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * TW-2, ACC-08: storage refuses to delete one of a deleted account's photo files (its folder is
     * read-only for a while). A file already missing counts as deleted. The refused file stays, so
     * the account's records stay too, out of sight, and nothing that names the file is lost. Once
     * storage lets go, the next run (here after a restart) deletes the file and then the records;
     * another account's file and records stay.
     */
    @Test
    fun aPhotoFileStorageRefusesToDeleteGoesOnALaterRunAfterARestart() = runBlocking {
        val dir = File(context.cacheDir, "account-partitions-test-photos")
        dir.deleteRecursively()
        val kept = File(dir, "growth-photos")
        val photos = AndroidGrowthPhotos(context, filesDir = dir, cacheDir = dir)
        val deleted = AccountState.Deleted(ReauthAccount("user-a", "a@example.com"))
        try {
            val db = open()
            val partitions = AccountPartitions(db)
            partitions.signedIn("user-b")
            recordWithPhoto(db, photos, PlantRepository(db).add("스투키"), "b")
            partitions.signedIn("user-a")
            val monstera = PlantRepository(db).add("몬스테라")
            recordWithPhoto(db, photos, monstera, "a1")
            recordWithPhoto(db, photos, monstera, "a2")
            assertTrue(File(kept, "p-a2").delete(), "A's second file is already missing")

            Os.chmod(kept.path, READ_ONLY_DIR)
            try {
                assertFalse(File(kept, "p-a1").delete(), "storage refuses to delete files in the folder")
                partitions.follow(deleted) { photos.delete(it) }
            } finally {
                Os.chmod(kept.path, WRITABLE_DIR)
            }
            assertTrue(photos.has("p-a1"), "the refused file is still there")
            assertEquals(Partition.Guest, partitions.active(), "nothing of A is shown")
            assertEquals(
                mapOf("plants" to 1, "schedules" to 0, "events" to 0, "growth" to 2, "photos" to 2),
                db.rowsOf("user-a") - "queue",
                "A's records stay while a file of theirs is left",
            )
            db.close()

            // Restart: the account is still deleted, so the removal runs again and storage lets go now.
            val reopened = open()
            val after = launch { followAccounts(MutableStateFlow(deleted), AccountPartitions(reopened), UnsentChanges.None) { photos.delete(it) } }
            withTimeoutOrNull(10_000) {
                while (photos.has("p-a1") || reopened.rowsOf("user-a").values.any { it > 0 }) delay(20)
            }
            after.cancelAndJoin()
            assertFalse(photos.has("p-a1"), "A's refused photo file is gone once storage lets go")
            assertTrue(photos.has("p-b"), "B's photo file stays")
            assertEquals(mapOf("plants" to 0, "schedules" to 0, "events" to 0, "growth" to 0, "photos" to 0, "queue" to 0), reopened.rowsOf("user-a"))
            assertEquals(1, reopened.rowsOf("user-b").getValue("photos"), "B's photo record stays")
            reopened.close()
        } finally {
            if (kept.exists()) Os.chmod(kept.path, WRITABLE_DIR)
            dir.deleteRecursively()
        }
    }

    /** A growth record of [plant] (in the active partition) with photo `p-[tag]` and its kept file. */
    private suspend fun recordWithPhoto(db: LeafdamDatabase, photos: AndroidGrowthPhotos, plant: Plant, tag: String) {
        val photo = GrowthPhoto("p-$tag", "content://media/external/images/media/$tag", "image/png", 3, morning)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-$tag", plant.id, due, "사진 $tag", photo, morning))
        assertTrue(photos.store("p-$tag", byteArrayOf(1, 2, 3)))
    }

    private companion object {
        /** rwx------: the app's own folder. */
        const val WRITABLE_DIR = 0b111_000_000

        /** r-x------: files in it can be read but not deleted. */
        const val READ_ONLY_DIR = 0b101_000_000
    }
}
