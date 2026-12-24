package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AccountState
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.jsonPrimitive

private const val A = "11111111-1111-1111-1111-111111111111"
private const val B = "22222222-2222-2222-2222-222222222222"

private val NOTHING = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

/**
 * Pulling the server's changes (docs/sync-pull.md) with several devices, each with its own Room
 * file and its own session on one server with sync_write's rules ([FakeSyncServer]): a new device
 * gets the account, changes go both ways, deletions stay deleted, nothing unsent is overwritten,
 * and no other account's row ever lands on a device or in another partition.
 */
class ServerPullTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..3).map { context.getDatabasePath("server-pull-test-$it.db") }
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()
    private val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val server = FakeSyncServer(session = null)
    private val opened = mutableListOf<LeafdamDatabase>()

    @BeforeTest
    @AfterTest
    fun deleteDatabases() {
        opened.forEach { it.close() }
        opened.clear()
        files.forEach { context.deleteDatabase(it.absolutePath) }
    }

    /** One device: its own Room file and its own session and connection on the shared server. */
    private inner class Device(number: Int) {
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, files[number - 1].absolutePath)
            .buildLeafdamDatabase().also { opened += it }
        val client = server.client(null)
        val photoFiles = MemoryPhotoFiles()
        val queue = ChangeQueue(db, client, photoFiles) { now }

        /** [userId] signs in here: the client's session, and the partition shown (taking guest records over). */
        suspend fun signIn(userId: String) {
            client.session = userId
            AccountPartitions(db).signedIn(userId)
        }

        suspend fun pull(userId: String): PullResult = checkNotNull(queue.pull(userId)) { "the server was not read" }

        suspend fun serverIdOf(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId

        suspend fun plantNamed(name: String): Plant = PlantRepository(db).getAll().single { it.name == name }

        suspend fun count(table: String): Int = db.useReaderConnection { connection ->
            connection.usePrepared("SELECT COUNT(*) FROM $table") { it.step(); it.getLong(0).toInt() }
        }

        /**
         * What this device shows for the account signed in, by server id so two devices compare:
         * plants, schedules, watering history and growth notes with every value they keep.
         */
        suspend fun picture(): List<String> = buildList {
            for (plant in PlantRepository(db).getAll()) {
                val plantId = serverIdOf("plants", plant.id.toString())
                add("plant $plantId ${plant.name} ${plant.location}")
                WateringScheduleRepository(db).scheduleFor(plant.id)?.let { add("schedule of $plantId: ${it.intervalDays} ${it.nextDueEpochDay}") }
                WateringRepository(db).historyFor(plant.id).forEach {
                    add("event ${serverIdOf("care_events", it.id)} of $plantId: ${it.copy(id = "", plantId = 0)}")
                }
                GrowthRepository(db).recordsFor(plant.id).forEach {
                    add("growth ${serverIdOf("growth_records", it.id)} of $plantId: ${it.copy(id = "", plantId = 0, photo = null)}")
                }
            }
        }.sorted()
    }

    private fun name(row: kotlinx.serialization.json.JsonObject) = row.getValue("name").jsonPrimitive.content

    @Test
    fun aNewDeviceGetsTheWholeAccountAndChangesGoBothWays() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val monstera = PlantRepository(one.db).add("몬스테라", "거실")
        WateringScheduleRepository(one.db).save(WateringSchedule(monstera.id, 7, due))
        assertIs<CloseResult.Closed>(WateringRepository(one.db).close(monstera.id, due, COMPLETED, "w-1", now, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-1", monstera.id, due, "새 잎", null, now))
        PlantRepository(one.db).add("스투키")
        PlantRepository(one.db).add("고무나무")
        assertEquals(0, one.queue.send(A))
        val writes = server.received.size

        // ACC-09: an empty device signs in and gets every record of the account, queued nowhere.
        val two = Device(2)
        two.signIn(A)
        assertEquals(emptyList(), two.picture())
        assertEquals(NOTHING.copy(written = 6), two.pull(A), "3 plants, a schedule, a watering, a growth note")
        assertEquals(one.picture(), two.picture())
        assertEquals(0, two.queue.count(A), "what came from the server is not sent back")
        AccountPartitions(two.db).signedIn(A)
        assertEquals(0, two.queue.count(A), "signing in again does not queue it either")
        assertEquals(writes, server.received.size, "a pull writes nothing on the server")
        assertEquals(
            listOf("몬스테라" to "거실", "스투키" to null, "고무나무" to null),
            PlantRepository(two.db).getAll().map { it.name to it.location },
            "listed in the order they were made, whatever their server ids",
        )

        // The new device changes what it got; its changes go on the versions it pulled, so no conflict.
        val restored = two.plantNamed("몬스테라")
        PlantRepository(two.db).update(restored.copy(name = "몬스테라 큰 화분"))
        val watered = WateringRepository(two.db).historyFor(restored.id).single()
        assertEquals(watered, WateringRepository(two.db).editableEvent(restored.id), "the restored watering can be corrected")
        assertIs<EditResult.Done>(WateringRepository(two.db).correct(watered.id, SKIPPED, now + 60_000))
        val note = GrowthRepository(two.db).recordsFor(restored.id).single()
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(two.db).save(note.id, restored.id, due, "새 잎 2장", null, now + 60_000))
        assertEquals(0, two.queue.send(A))
        assertNotEquals(one.picture(), two.picture())

        // The first device gets them on its next pull: the plant, the watering, the schedule it moved, the note.
        assertEquals(NOTHING.copy(written = 4), one.pull(A))
        assertEquals(two.picture(), one.picture())
        assertEquals("몬스테라 큰 화분", PlantRepository(one.db).get(monstera.id)?.name)
        assertEquals(SKIPPED, WateringRepository(one.db).historyFor(monstera.id).single().kind)
        for (table in listOf("plants", "watering_schedules", "care_events", "growth_records")) {
            for (row in server.rowsOf(table)) {
                val localId = checkNotNull(one.db.pullDao().localIdOf(table, row.getValue("id").jsonPrimitive.content)) { table }
                assertEquals(
                    row.getValue("server_version").jsonPrimitive.content.toLong(),
                    one.db.syncDao().row(table, localId)?.serverVersion,
                    "$table: the first device knows the server's version",
                )
            }
        }

        // Nothing new: pulling again changes nothing on either device and sends nothing.
        assertEquals(NOTHING, one.pull(A))
        assertEquals(NOTHING, two.pull(A))
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun theLongestMemoIsSavedEditedAndSyncedWhole() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = PlantRepository(one.db).add("몬스테라")
        val first = "잎🌱\n".repeat(1000)
        assertEquals(4000, first.length)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-1", plant.id, due, first, null, now))
        assertEquals(0, one.queue.send(A))

        val two = Device(2)
        two.signIn(A)
        two.pull(A)
        val pulled = GrowthRepository(two.db).recordsFor(two.plantNamed("몬스테라").id).single()
        assertEquals(first, pulled.memo)

        val second = "끝🌱\n".repeat(1000)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(two.db).save(pulled.id, pulled.plantId, due, second, null, now + 60_000))
        assertEquals(0, two.queue.send(A))
        one.pull(A)
        assertEquals(second, GrowthRepository(one.db).recordsFor(plant.id).single().memo)
    }

    @Test
    fun deletedRowsDisappearFromEveryDeviceAndNeverComeBack() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val monstera = PlantRepository(one.db).add("몬스테라")
        WateringScheduleRepository(one.db).save(WateringSchedule(monstera.id, 7, due))
        assertIs<CloseResult.Closed>(WateringRepository(one.db).close(monstera.id, due, COMPLETED, "w-1", now, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-1", monstera.id, due, "새 잎", null, now))
        val photo = GrowthPhoto("p-2", "content://picker/2", "image/jpeg", 10, now)
        one.photoFiles.files["p-2"] = ByteArray(10)
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-2", monstera.id, due, "꽃눈", photo, now))
        val stuckey = PlantRepository(one.db).add("스투키")
        WateringScheduleRepository(one.db).save(WateringSchedule(stuckey.id, 14, due))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-3", stuckey.id, due, "새 촉", null, now))
        assertEquals(0, one.queue.send(A))

        // Another device deletes 스투키 (its schedule and note stay live under the deleted plant) and one note.
        server.deleteElsewhere("plants", one.serverIdOf("plants", stuckey.id.toString()))
        server.deleteElsewhere("growth_records", one.serverIdOf("growth_records", "g-2"))

        // An empty device restores only what is not deleted, nothing under a deleted plant either.
        val two = Device(2)
        two.signIn(A)
        assertEquals(NOTHING.copy(written = 4), two.pull(A), "몬스테라, its schedule, the watering, 새 잎")
        assertEquals(listOf("몬스테라"), PlantRepository(two.db).getAll().map { it.name })
        assertEquals(1, two.count("plants"), "no hidden copy in another partition either")
        assertEquals(1, two.count("growth_records"))
        assertEquals(1, two.count("watering_schedules"))

        // The device that had them takes them off: the plant with everything under it, the note with its photo.
        assertEquals(NOTHING.copy(removed = 2, droppedPhotoIds = listOf("p-2")), one.pull(A))
        assertEquals(two.picture(), one.picture())
        assertEquals(1, one.count("plants"))
        assertEquals(0, one.count("growth_photos"))
        assertNull(one.db.syncDao().row("plants", stuckey.id.toString()))
        assertNull(one.db.syncDao().row("growth_records", "g-3"))

        // Pulling again brings nothing back on either device.
        assertEquals(NOTHING, one.pull(A))
        assertEquals(NOTHING, two.pull(A))
        assertEquals(listOf("몬스테라"), PlantRepository(one.db).getAll().map { it.name })

        // A deleted watering goes too; a third, empty device ends up the same as the other two.
        server.deleteElsewhere("care_events", one.serverIdOf("care_events", "w-1"))
        assertEquals(NOTHING.copy(removed = 1), two.pull(A))
        assertEquals(emptyList(), WateringRepository(two.db).historyFor(two.plantNamed("몬스테라").id))
        assertEquals(NOTHING.copy(removed = 1), one.pull(A))
        val three = Device(3)
        three.signIn(A)
        assertEquals(NOTHING.copy(written = 3), three.pull(A))
        assertEquals(one.picture(), three.picture())
        assertEquals(two.picture(), three.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A) + three.queue.count(A))
    }

    @Test
    fun anotherAccountsRowsNeverReachTheDeviceOrAnotherPartition() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val monstera = PlantRepository(one.db).add("몬스테라")
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(B)
        PlantRepository(two.db).add("스투키")
        assertEquals(0, two.queue.send(B))

        // B's device reads B's rows only.
        assertEquals(NOTHING, two.pull(B), "B's own plant, already known")
        assertEquals(listOf("스투키"), PlantRepository(two.db).getAll().map { it.name })
        assertEquals(1, two.count("plants"))

        // A pull for A needs A's session: with B's session the server is not even asked.
        val reads = server.reads
        assertNull(two.queue.pull(A))
        assertEquals(reads, server.reads)

        // A broken server that answers with A's rows too: none of them is written for B.
        server.readsLeakOtherAccounts = true
        assertEquals(NOTHING, two.pull(B))
        assertEquals(1, two.count("plants"))
        server.readsLeakOtherAccounts = false

        // A signs in on B's device: A's rows go into A's partition, B's stay B's.
        AccountPartitions(two.db).show(Partition.Guest)
        two.signIn(A)
        assertEquals(NOTHING.copy(written = 1), two.pull(A))
        assertEquals(listOf("몬스테라"), PlantRepository(two.db).getAll().map { it.name })
        AccountPartitions(two.db).show(Partition.Guest)
        two.signIn(B)
        assertEquals(listOf("스투키"), PlantRepository(two.db).getAll().map { it.name })

        // Pulled while B's partition is shown (the session changed first), A's change still lands in A's partition only.
        server.changeElsewhere("plants", one.serverIdOf("plants", monstera.id.toString()), "name", "몬스테라 2")
        two.client.session = A
        assertEquals(NOTHING.copy(written = 1), two.pull(A))
        assertEquals(listOf("스투키"), PlantRepository(two.db).getAll().map { it.name })
        AccountPartitions(two.db).signedIn(A)
        assertEquals(listOf("몬스테라 2"), PlantRepository(two.db).getAll().map { it.name })

        // Nothing of either account was queued for the other, and the server keeps each account's own rows.
        assertEquals(0, two.queue.count(A) + two.queue.count(B))
        assertEquals(setOf("몬스테라 2" to A, "스투키" to B), server.rowsOf("plants").map { name(it) to it.getValue("user_id").jsonPrimitive.content }.toSet())
    }

    /** CF-1, CF-2: a row this device changed and has not sent keeps its value and the version it was changed on. */
    @Test
    fun aRowWithAnUnsentChangeIsLeftForTheServerToJudge() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = PlantRepository(one.db).add("몬스테라")
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-1", plant.id, due, "새 잎", null, now))
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        two.pull(A)
        val mine = two.plantNamed("몬스테라")
        val note = GrowthRepository(two.db).recordsFor(mine.id).single()

        // Offline on the second device: rename the plant and edit the note; the try fails.
        two.client.reachable = false
        PlantRepository(two.db).update(mine.copy(name = "내 이름"))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(two.db).save(note.id, mine.id, due, "내 메모", null, now))
        assertEquals(2, two.queue.send(A))

        // Meanwhile the first device renames the plant and adds a note, and the old note is deleted elsewhere.
        PlantRepository(one.db).update(plant.copy(name = "다른 기기 이름"))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(one.db).save("g-2", plant.id, due, "꽃눈", null, now))
        assertEquals(0, one.queue.send(A))
        server.deleteElsewhere("growth_records", one.serverIdOf("growth_records", "g-1"))

        // Back online: the new note comes in; the two changed rows stay as this device has them.
        two.client.reachable = true
        assertEquals(NOTHING.copy(written = 1, heldBack = 2), two.pull(A))
        assertEquals("내 이름", PlantRepository(two.db).get(mine.id)?.name, "no silent overwrite of an unsent change")
        assertEquals(setOf("내 메모", "꽃눈"), GrowthRepository(two.db).recordsFor(mine.id).map { it.memo }.toSet())
        assertEquals(1L, two.db.syncDao().row("plants", mine.id.toString())?.serverVersion, "still the version it changed")

        // So its changes meet the server's version check and wait as conflicts for the user (CF-1), overwriting nothing.
        assertEquals(2, two.queue.send(A))
        assertEquals(SyncState.CONFLICT, two.db.syncStatuses().first().plant(mine.id))
        assertEquals("다른 기기 이름", server.rowsOf("plants").single().let(::name))
        assertEquals(NOTHING.copy(heldBack = 2), two.pull(A), "still held back while the conflict waits")
    }

    /** SV-3: no polling or live subscription; the server is read once each time sync starts. */
    @Test
    fun syncWhileOnlineReadsTheServerOnceOnEachConnectionAndSignIn() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        val plant = PlantRepository(one.db).add("몬스테라")
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        val accounts = MutableStateFlow<AccountState>(AccountState.SignedOut)
        val online = MutableStateFlow(false)
        val pulls = CopyOnWriteArrayList<PullResult>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch { syncWhileOnline(two.queue, accounts, online, onPulled = { pulls += it }) }
            accounts.value = AccountState.SignedIn(A, "a@leafdam.test")
            delay(500)
            assertEquals(0, server.reads, "offline: not read")

            online.value = true // reconnection
            withTimeout(5_000) { while (pulls.size < 1) delay(50) }
            assertEquals(listOf("몬스테라"), PlantRepository(two.db).getAll().map { it.name })

            PlantRepository(one.db).update(plant.copy(name = "몬스테라 2"))
            assertEquals(0, one.queue.send(A))
            delay(1_000)
            assertEquals(1, server.reads, "no polling")
            assertEquals(listOf("몬스테라"), PlantRepository(two.db).getAll().map { it.name })

            online.value = false
            delay(300)
            online.value = true
            withTimeout(5_000) { while (pulls.size < 2) delay(50) }
            assertEquals(listOf("몬스테라 2"), PlantRepository(two.db).getAll().map { it.name })

            accounts.value = AccountState.SignedOut
            delay(300)
            accounts.value = AccountState.SignedIn(A, "a@leafdam.test") // sign-in
            withTimeout(5_000) { while (pulls.size < 3) delay(50) }
            assertEquals(listOf(NOTHING.copy(written = 1), NOTHING.copy(written = 1), NOTHING), pulls.toList())
            assertEquals(3, server.reads)

            // Sending still goes on after the pull: a change saved now reaches the server.
            PlantRepository(two.db).add("스투키")
            withTimeout(5_000) { while (server.rowsOf("plants").size < 2) delay(50) }
        } finally {
            scope.cancel()
        }
    }

    /**
     * Back on screen, Accounts still shows the account while the client reads its stored session
     * again (supabase-kt drops it in the background): the sync waits for the session and then reads
     * the server, instead of finding none and waiting for the next entry.
     */
    @Test
    fun syncBackOnScreenWaitsForTheClientsSessionBeforeReading() = runBlocking {
        val one = Device(1)
        one.signIn(A)
        PlantRepository(one.db).add("몬스테라")
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        two.client.session = null // still being read back from storage
        val pulls = CopyOnWriteArrayList<PullResult>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch {
                syncWhileOnline(two.queue, MutableStateFlow(AccountState.SignedIn(A, "a@leafdam.test")), MutableStateFlow(true), onPulled = { pulls += it })
            }
            delay(500)
            assertEquals(0, server.reads, "no session yet: nothing read")
            two.client.session = A
            withTimeout(5_000) { while (pulls.isEmpty()) delay(50) }
            assertEquals(listOf(NOTHING.copy(written = 1)), pulls.toList())
            assertEquals(listOf("몬스테라"), PlantRepository(two.db).getAll().map { it.name })
        } finally {
            scope.cancel()
        }
    }
}
