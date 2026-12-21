package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AccountState
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val A = "11111111-1111-1111-1111-111111111111"
private const val B = "22222222-2222-2222-2222-222222222222"

/**
 * The change queue against the real Room file and a server with sync_write's rules
 * ([FakeSyncServer]); docs/sync-push.md. SYNC-n are the cases of docs/sync-acceptance-scenarios.md.
 */
class ChangeQueueTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("change-queue-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()

    /** 2027-01-12 08:00 in Seoul; tests move it to let retry waits pass. */
    private var now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val server = FakeSyncServer(session = A)

    private fun open(): LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    private fun queueOf(db: LeafdamDatabase) = ChangeQueue(db, server, MemoryPhotoFiles()) { now }

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    /** One queue row as stored. */
    private data class Item(
        val table: String,
        val localId: String,
        val userId: String,
        val state: String,
        val attempts: Int,
        val nextAttemptAt: Long,
        val sent: Boolean,
    )

    private suspend fun LeafdamDatabase.items(): List<Item> = useReaderConnection { connection ->
        connection.usePrepared(
            "SELECT table_name, local_id, user_id, state, attempts, next_attempt_at_epoch_ms, request IS NOT NULL FROM sync_queue ORDER BY seq",
        ) { statement ->
            buildList {
                while (statement.step()) {
                    add(
                        Item(
                            statement.getText(0), statement.getText(1), statement.getText(2), statement.getText(3),
                            statement.getInt(4), statement.getLong(5), statement.getBoolean(6),
                        ),
                    )
                }
            }
        }
    }

    private suspend fun LeafdamDatabase.serverIdOf(table: String, localId: String): String =
        checkNotNull(syncDao().row(table, localId)).serverId

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNullSafe()

    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? = if (isString) content else content.takeIf { it != "null" }

    private fun requestTables() = server.received.map { it.second.getValue("table_name").jsonPrimitive.content }

    /** A plant of the active account with a schedule due today. */
    private suspend fun plantDueToday(db: LeafdamDatabase, name: String): Plant {
        val plant = PlantRepository(db).add(name, "거실")
        WateringScheduleRepository(db).save(WateringSchedule(plant.id, 7, due))
        return plant
    }

    @Test
    fun onlyAccountRecordsAreQueuedEachRowOnceAndForTheAccountThatMadeThem() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        val guest = plantDueToday(db, "손님 식물")
        assertEquals(emptyList(), db.items(), "records without an account are not queued")

        partitions.signedIn(A) // AB-1: A takes the guest plant over, and it goes to A's queue
        val plantKey = guest.id.toString()
        assertEquals(listOf("plants" to plantKey, "watering_schedules" to plantKey), db.items().map { it.table to it.localId })

        // Changes of a row that has not been sent yet join its waiting item.
        PlantRepository(db).update(guest.copy(name = "몬스테라"))
        PlantRepository(db).update(guest.copy(name = "몬스테라", location = "창가"))
        WateringScheduleRepository(db).save(WateringSchedule(guest.id, 5, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(guest.id, due, COMPLETED, "w-1", now, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-1", guest.id, due, "새 잎", null, now))
        assertEquals(
            listOf("plants" to plantKey, "watering_schedules" to plantKey, "care_events" to "w-1", "growth_records" to "g-1"),
            db.items().map { it.table to it.localId },
        )
        partitions.signedIn(A) // signing in again queues nothing twice
        assertEquals(4, db.items().size)

        // B's records go to B; A's items stay A's whichever partition is shown (CF-5).
        partitions.show(Partition.Guest)
        partitions.signedIn(B)
        val stuckey = PlantRepository(db).add("스투키")
        val queue = queueOf(db)
        assertEquals(4, queue.count(A))
        assertEquals(1, queue.count(B))
        assertEquals(setOf(A), db.items().filter { it.localId != stuckey.id.toString() }.map { it.userId }.toSet())
        assertEquals(B, db.items().single { it.localId == stuckey.id.toString() }.userId)
        assertTrue(db.items().all { it.state == "waiting" && it.attempts == 0 && !it.sent })
        db.close()
    }

    /** SYNC-01, SYNC-02: complete and correct a watering offline; nothing is lost and it all goes once online. */
    @Test
    fun offlineChangesStayOnTheDeviceAndGoOutInOrderOnceOnline() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        server.reachable = false
        val plant = plantDueToday(db, "몬스테라")
        assertIs<CloseResult.Closed>(WateringRepository(db).close(plant.id, due, COMPLETED, "w-1", now, seoul))
        assertIs<EditResult.Done>(WateringRepository(db).correct("w-1", SKIPPED, now + 60_000))
        assertEquals(3, queue.count(A))

        // A try while offline: the first change fails and waits 10 s; the rest have not been tried.
        assertEquals(3, queue.send(A, early = false))
        val plantKey = plant.id.toString()
        assertEquals(
            listOf(
                Item("plants", plantKey, A, "failed", 1, now + 10_000, sent = true),
                Item("watering_schedules", plantKey, A, "waiting", 0, 0, sent = false),
                Item("care_events", "w-1", A, "waiting", 0, 0, sent = false),
            ),
            db.items(),
        )
        val statuses = db.syncStatuses().first()
        assertEquals(SyncState.FAILED, statuses.plant(plant.id))
        assertEquals(SyncState.WAITING, statuses.event("w-1"))
        assertEquals(SyncState.FAILED, statuses.anyOfPlant(plant.id))
        assertEquals(listOf("w-1"), WateringRepository(db).historyFor(plant.id).map { it.id }, "local first: the record is kept")
        assertEquals(SKIPPED, WateringRepository(db).historyFor(plant.id).single().kind)

        // Back online, before the wait is over: a regular try sends nothing; children wait for their plant.
        server.reachable = true
        assertEquals(3, queue.send(A, early = false))
        assertEquals(emptyList(), server.received)

        // The connection came back: everything goes, in order, each row once.
        assertEquals(0, queue.send(A))
        assertEquals(listOf("plants", "watering_schedules", "care_events"), requestTables())
        assertEquals(emptyList(), db.items())
        assertNull(db.syncStatuses().first().anyOfPlant(plant.id))
        val event = server.rowsOf("care_events").single()
        assertEquals("skipped", event.text("kind"), "the event as it is now: corrected while offline")
        assertEquals(db.serverIdOf("care_events", "w-1"), event.text("id"))
        assertEquals(server.received.last().first, event.text("request_id"), "the creating request names the event")
        assertEquals("2027-01-12", event.text("recorded_on"))
        assertEquals(1, server.rowsOf("plants").size)
        val schedule = checkNotNull(WateringScheduleRepository(db).scheduleFor(plant.id))
        assertEquals(serverDate(schedule.nextDueEpochDay), server.rowsOf("watering_schedules").single().text("next_due_on"))
        assertEquals(1L, db.syncDao().row("care_events", "w-1")?.serverVersion)

        assertEquals(0, queue.send(A))
        assertEquals(3, server.received.size, "nothing left to send")
        db.close()
    }

    /** SYNC-03a and SYNC-04: an answer lost on the way back; the resend is the same request and writes nothing again. */
    @Test
    fun aLostAnswerIsResentAsTheSameRequestAndTheServerWritesOnce() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        val plant = PlantRepository(db).add("몬스테라")
        server.loseNextAnswer = true
        assertEquals(1, queue.send(A))
        assertEquals(1, server.rowsOf("plants").size, "the server wrote it")
        assertEquals("failed", db.items().single().state, "the device does not know")

        // A change made meanwhile is a new request after the first one.
        PlantRepository(db).update(plant.copy(name = "몬스테라 2"))
        assertEquals(listOf(true, false), db.items().map { it.sent })
        assertEquals(0, queue.send(A))
        val (first, resent, change) = server.received
        assertEquals(first, resent, "same request_id, same request")
        assertNotEquals(first.first, change.first)
        assertEquals(1L, change.second["base_version"]?.jsonPrimitive?.long)
        val row = server.rowsOf("plants").single()
        assertEquals("몬스테라 2", row.text("name"))
        assertEquals(2L, row.getValue("server_version").jsonPrimitive.long)

        // SYNC-04: the answer of a change is lost; the resend gets the recorded answer, not a conflict.
        PlantRepository(db).update(plant.copy(name = "몬스테라 3"))
        server.loseNextAnswer = true
        assertEquals(1, queue.send(A))
        assertEquals(0, queue.send(A))
        assertEquals(3L, server.rowsOf("plants").single().getValue("server_version").jsonPrimitive.long)
        assertEquals(3L, db.syncDao().row("plants", plant.id.toString())?.serverVersion)
        assertEquals(emptyList(), db.items())
        db.close()
    }

    /** CF-1: another device changed the row first. The server keeps its value, this device keeps its own, nothing merges. */
    @Test
    fun aConflictWaitsForTheUserAndHoldsOnlyThatRow() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        val plant = PlantRepository(db).add("몬스테라")
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-1", plant.id, due, "새 잎", null, now))
        assertEquals(0, queue.send(A))
        val plantId = db.serverIdOf("plants", plant.id.toString())
        server.changeElsewhere("plants", plantId, "name", "다른 기기 이름")

        PlantRepository(db).update(plant.copy(name = "내 이름"))
        assertEquals(1, queue.send(A))
        val conflict = db.items().single()
        assertEquals("conflict", conflict.state)
        val answer = kotlinx.serialization.json.Json.parseToJsonElement(
            checkNotNull(db.syncDao().heads(A).single().answer),
        ).jsonObject
        assertEquals("다른 기기 이름", answer.getValue("row").jsonObject.text("name"), "kept for the conflict screen")
        assertEquals("내 이름", PlantRepository(db).get(plant.id)?.name, "this device's value stays")
        assertEquals("다른 기기 이름", server.rowsOf("plants").single().text("name"), "no silent overwrite")
        assertEquals(SyncState.CONFLICT, db.syncStatuses().first().plant(plant.id))

        // Later changes of that row wait behind the conflict; other rows still go.
        PlantRepository(db).update(plant.copy(name = "내 이름 2"))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-1", plant.id, due, "새 잎 3장", null, now))
        val before = server.received.size
        assertEquals(1, queue.send(A))
        assertEquals(listOf("growth_records"), requestTables().drop(before))
        assertEquals("새 잎 3장", server.rowsOf("growth_records").single().text("memo"))
        assertEquals(listOf("conflict", "waiting"), db.items().map { it.state })
        db.close()
    }

    /** I-2, CF-5: an account's changes go only with its own session. */
    @Test
    fun nothingIsSentWithAnotherAccountsSession() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        PlantRepository(db).add("몬스테라")
        server.session = B
        assertEquals(1, queue.send(A))
        assertEquals(0, queue.send(B))
        server.session = null
        assertEquals(1, queue.send(A))
        assertEquals(emptyList(), server.received)
        assertEquals(listOf(false), db.items().map { it.sent }, "not even prepared for sending")

        server.session = A
        assertEquals(0, queue.send(A))
        assertEquals(A, server.rowsOf("plants").single().text("user_id"))
        db.close()
    }

    /** SYNC-02, D-2 as built: each failure doubles the wait; a failing row does not hold other rows back. */
    @Test
    fun failedSendsWaitLongerEachTimeAndOtherRowsStillGo() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        val first = PlantRepository(db).add("몬스테라")
        assertEquals(0, queue.send(A))
        val second = PlantRepository(db).add("스투키")

        server.failWith = 503
        assertEquals(1, queue.send(A, early = false))
        assertEquals(listOf(Item("plants", second.id.toString(), A, "failed", 1, now + 10_000, sent = true)), db.items())

        // While it waits, a change of another row goes at once.
        server.failWith = null
        PlantRepository(db).update(first.copy(name = "몬스테라 2"))
        assertEquals(1, queue.send(A, early = false))
        assertEquals("몬스테라 2", server.rowsOf("plants").single().text("name"))

        server.failWith = 503
        now += 9_999
        assertEquals(1, queue.send(A, early = false))
        assertEquals(1, db.items().single().attempts, "not tried before the wait is over")
        now += 1
        queue.send(A, early = false)
        assertEquals(Item("plants", second.id.toString(), A, "failed", 2, now + 20_000, sent = true), db.items().single())
        now += 20_000
        queue.send(A, early = false)
        assertEquals(Item("plants", second.id.toString(), A, "failed", 3, now + 40_000, sent = true), db.items().single())
        assertEquals(now + 40_000, queue.nextRetryAt(A))

        server.failWith = null
        now += 40_000
        assertEquals(0, queue.send(A, early = false))
        assertEquals(setOf("몬스테라 2", "스투키"), server.rowsOf("plants").map { it.text("name") }.toSet())
        assertNull(queue.nextRetryAt(A))
        db.close()
    }

    /**
     * The server refused the session itself (HTTP 401: ended elsewhere, account deleted,
     * docs/withdrawal.md): the round stops there, since no later change would go with that session.
     */
    @Test
    fun aRefusedSessionStopsTheRound() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        val first = PlantRepository(db).add("몬스테라")
        val second = PlantRepository(db).add("스투키")

        server.failWith = 401
        assertEquals(2, queue.send(A))
        assertEquals(
            listOf(
                Item("plants", first.id.toString(), A, "failed", 1, now + 10_000, sent = true),
                Item("plants", second.id.toString(), A, "waiting", 0, 0, sent = false),
            ),
            db.items(),
        )
        db.close()
    }

    @Test
    fun waitingChangesSurviveARestart() = runBlocking {
        val first = open()
        AccountPartitions(first).signedIn(A)
        server.reachable = false
        val plant = plantDueToday(first, "몬스테라")
        queueOf(first).send(A)
        first.close()

        val reopened = open()
        assertEquals(2, queueOf(reopened).count(A))
        server.reachable = true
        assertEquals(0, queueOf(reopened).send(A))
        assertEquals(listOf("plants", "watering_schedules"), requestTables())
        assertEquals("거실", server.rowsOf("plants").single().text("location"))
        val plantId = reopened.serverIdOf("plants", plant.id.toString())
        assertEquals(plantId, server.rowsOf("watering_schedules").single().text("id"), "a schedule shares its plant's server id")
        assertEquals(plantId, server.rowsOf("watering_schedules").single().text("plant_id"))
        reopened.close()
    }

    /** No live subscription: a change goes out as it is saved, and a failed one when its wait is over. */
    @Test
    fun keepSendingSendsEachChangeAsSavedAndRetriesWhenTheWaitIsOver() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = ChangeQueue(db, server, MemoryPhotoFiles()) { System.currentTimeMillis() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch { queue.keepSending(A) }
            PlantRepository(db).add("몬스테라")
            withTimeout(5_000) { while (server.rowsOf("plants").size < 1) delay(50) }

            server.reachable = false
            PlantRepository(db).add("스투키")
            withTimeout(5_000) { while (db.items().firstOrNull()?.state != "failed") delay(50) }
            server.reachable = true
            val failedAt = System.currentTimeMillis()
            withTimeout(20_000) { while (server.rowsOf("plants").size < 2) delay(100) }
            assertTrue(System.currentTimeMillis() - failedAt >= 9_000, "retried after the 10 s wait, not before")
            // The server keeps the row before its answer reaches the queue: wait for the queue to settle it.
            withTimeout(5_000) { while (db.items().isNotEmpty()) delay(50) }
        } finally {
            scope.cancel()
        }
        db.close()
    }

    /** Sync runs only for a signed-in account with a connection, and a new connection sends what waited. */
    @Test
    fun syncWhileOnlineSendsOnlyWhileSignedInAndConnected() = runBlocking {
        val db = open()
        AccountPartitions(db).signedIn(A)
        val queue = queueOf(db)
        val accounts = MutableStateFlow<AccountState>(AccountState.SignedIn(A, "a@leafdam.test"))
        val online = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch { syncWhileOnline(queue, accounts, online) }
            PlantRepository(db).add("몬스테라")
            delay(1_000)
            assertEquals(emptyList(), server.received, "offline: not even tried")
            assertEquals("waiting", db.items().single().state)

            online.value = true
            withTimeout(5_000) { while (server.rowsOf("plants").size < 1) delay(50) }

            accounts.value = AccountState.SignedIn(A, "a@leafdam.test", offline = true)
            PlantRepository(db).add("스투키")
            delay(1_000)
            assertEquals(1, server.received.size, "the session could not be refreshed: wait")
            accounts.value = AccountState.SignedIn(A, "a@leafdam.test")
            withTimeout(5_000) { while (server.rowsOf("plants").size < 2) delay(50) }

            accounts.value = AccountState.SignedOut
            AccountPartitions(db).signedIn(A) // the record is A's but A is not signed in on the client
            PlantRepository(db).add("고무나무")
            delay(1_000)
            assertEquals(2, server.received.size)
        } finally {
            scope.cancel()
        }
        db.close()
    }
}
