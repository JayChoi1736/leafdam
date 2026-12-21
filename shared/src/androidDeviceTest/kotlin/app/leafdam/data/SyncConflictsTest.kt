package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val A = "11111111-1111-1111-1111-111111111111"

private val NOTHING = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

/**
 * Two devices of one account changing the same records (docs/sync-conflicts.md), each with its own
 * Room file and session on one server with sync_write's rules ([FakeSyncServer]). CF-1, SYNC-06:
 * only the device that syncs later gets a conflict, keeps its own value marked 충돌 until the user
 * picks, never merges fields, and the pick ends up on both devices and the server. CF-4, SYNC-05:
 * two completions of the same day stay two, with no conflict, and deleting one deletes it everywhere.
 */
class SyncConflictsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..2).map { context.getDatabasePath("sync-conflicts-test-$it.db") }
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

    private inner class Device(number: Int) {
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, files[number - 1].absolutePath)
            .buildLeafdamDatabase().also { opened += it }
        val client = server.client(null)
        val queue = ChangeQueue(db, client, MemoryPhotoFiles()) { now }
        val conflicts = SyncConflicts(db)
        val plants = PlantRepository(db)
        val watering = WateringRepository(db)
        val schedules = WateringScheduleRepository(db)
        val growth = GrowthRepository(db)

        suspend fun signIn(userId: String) {
            client.session = userId
            AccountPartitions(db).signedIn(userId)
        }

        suspend fun pull(): PullResult = checkNotNull(queue.pull(A)) { "the server was not read" }

        suspend fun plant(): Plant = plants.getAll().single()

        suspend fun serverIdOf(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId

        suspend fun statuses(): SyncStatuses = db.syncStatuses().first()

        /** What this device shows, by server id so two devices compare. */
        suspend fun picture(): List<String> = buildList {
            for (plant in plants.getAll()) {
                val plantId = serverIdOf("plants", plant.id.toString())
                add("plant $plantId ${plant.name} ${plant.location}")
                schedules.scheduleFor(plant.id)?.let { add("schedule of $plantId: ${it.intervalDays} ${it.nextDueEpochDay}") }
                watering.historyFor(plant.id).forEach {
                    add("event ${serverIdOf("care_events", it.id)} of $plantId: ${it.copy(id = "", plantId = 0)}")
                }
                growth.recordsFor(plant.id).forEach {
                    add("growth ${serverIdOf("growth_records", it.id)} of $plantId: ${it.copy(id = "", plantId = 0, photo = null)}")
                }
            }
        }.sorted()
    }

    /** Device one makes a plant (and what [setUp] adds) and sends it; device two, empty, signs in and pulls it. */
    private suspend fun twoDevices(setUp: suspend Device.(Plant) -> Unit = {}): Pair<Device, Device> {
        val one = Device(1)
        one.signIn(A)
        val plant = one.plants.add("몬스테라", "거실")
        one.setUp(plant)
        assertEquals(0, one.queue.send(A))
        val two = Device(2)
        two.signIn(A)
        two.pull()
        assertEquals(one.picture(), two.picture())
        return one to two
    }

    private fun serverRow(table: String): JsonObject = server.rowsOf(table).single()

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun onlyTheLaterDeviceGetsTheConflictAndTakingTheOtherValueEndsTheSameEverywhere() = runBlocking {
        val (one, two) = twoDevices { assertIs<GrowthSaveResult.Saved>(growth.save("g-1", it.id, due, "흙 마름", null, now)) }
        val note1 = one.growth.recordsFor(one.plant().id).single()
        val plant2 = two.plant()
        val note2 = two.growth.recordsFor(plant2.id).single()

        // SYNC-06: both offline, each changes the note made on version 1; device one comes back first.
        one.client.reachable = false
        two.client.reachable = false
        one.growth.save(note1.id, note1.plantId, due, "물 500ml", null, now + 1_000)
        two.growth.save(note2.id, plant2.id, due, "물 300ml", null, now + 2_000)
        one.client.reachable = true
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(1, two.queue.send(A), "the stale change waits for the user")

        // Only device two has a conflict; device one shows nothing.
        assertEquals(emptyList(), one.conflicts.forPlant(note1.plantId))
        assertNull(one.statuses().growthRecord(note1.id))
        val conflict = two.conflicts.forPlant(plant2.id).single()
        assertEquals(RecordValues.GrowthValues(due, "물 300ml"), conflict.mine)
        assertEquals(RecordValues.GrowthValues(due, "물 500ml"), conflict.theirs)

        // Until the pick, device two keeps and shows its own value marked 충돌; a pull or a send changes nothing.
        assertEquals(SyncState.CONFLICT, two.statuses().growthRecord(note2.id))
        assertEquals(NOTHING.copy(heldBack = 1), two.pull())
        val writes = server.received.size
        assertEquals(1, two.queue.send(A))
        assertEquals(writes, server.received.size, "a conflict is not sent again by itself")
        assertEquals("물 300ml", two.growth.recordsFor(plant2.id).single().memo)

        // Another partition shown on device two: its conflicts are not there to pick.
        AccountPartitions(two.db).show(Partition.Guest)
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        assertFalse(two.conflicts.resolve(conflict, ConflictChoice.THEIRS))
        AccountPartitions(two.db).signedIn(A)

        // 5a: device two takes the other device's value; nothing is sent and every place says 물 500ml.
        assertTrue(two.conflicts.resolve(conflict, ConflictChoice.THEIRS))
        assertEquals("물 500ml", two.growth.recordsFor(plant2.id).single().memo)
        assertNull(two.statuses().growthRecord(note2.id))
        assertEquals(0, two.queue.count(A))
        assertEquals(0, two.queue.send(A))
        assertEquals(writes, server.received.size)
        assertEquals(NOTHING, two.pull())
        assertEquals(NOTHING, one.pull())
        assertEquals(one.picture(), two.picture())
        assertEquals("물 500ml" to "2", serverRow("growth_records").let { it.text("memo") to it.text("server_version") })

        // The same pick from a screen that is no longer current changes nothing.
        assertFalse(two.conflicts.resolve(conflict, ConflictChoice.MINE))
        assertEquals(0, two.queue.count(A))
    }

    @Test
    fun keepingThisDevicesValueSendsTheWholeRecordOnTheServersVersionAndNothingIsMerged() = runBlocking {
        val (one, two) = twoDevices()
        val plant1 = one.plant()
        val plant2 = two.plant()

        // CF-1: device one renames, device two moves the plant: other fields, still one record.
        one.plants.update(plant1.copy(name = "몬스테라 큰 화분"))
        assertEquals(0, one.queue.send(A))
        two.plants.update(plant2.copy(location = "베란다"))
        assertEquals(1, two.queue.send(A))
        val firstTry = server.received.last()
        val conflict = two.conflicts.forPlant(plant2.id).single()
        assertEquals(RecordValues.PlantValues("몬스테라", "베란다"), conflict.mine)
        assertEquals(RecordValues.PlantValues("몬스테라 큰 화분", "거실"), conflict.theirs)
        assertEquals("몬스테라" to "베란다", two.plant().let { it.name to it.location }, "no field of the other value came in")

        // 5b: device two keeps its value. It goes out as a new request on version 2 and becomes version 3.
        assertTrue(two.conflicts.resolve(conflict, ConflictChoice.MINE))
        assertEquals(SyncState.WAITING, two.statuses().plant(plant2.id))
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        assertEquals(0, two.queue.send(A))
        val (requestId, request) = server.received.last()
        assertNotEquals(firstTry.first, requestId, "a pick is a new change")
        assertEquals("2", request.getValue("base_version").jsonPrimitive.content)
        val stored = serverRow("plants")
        assertEquals(listOf("몬스테라", "베란다", "3"), listOf(stored.text("name"), stored.text("location"), stored.text("server_version")))

        // Device one gets the picked record whole on its next pull and never had a conflict.
        assertEquals(NOTHING.copy(written = 1), one.pull())
        assertEquals("몬스테라" to "베란다", one.plant().let { it.name to it.location })
        assertEquals(emptyList(), one.conflicts.forPlant(plant1.id))
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun aWateringRecordAndTheScheduleItMovedConflictEachAsAWholeRecord() = runBlocking {
        val (one, two) = twoDevices {
            schedules.save(WateringSchedule(it.id, 7, due))
            assertIs<CloseResult.Closed>(watering.close(it.id, due, COMPLETED, "w-1", now, seoul))
        }
        val plant2 = two.plant()
        val event2 = two.watering.historyFor(plant2.id).single()

        // Offline, device one cancels the watering and device two corrects it to skipped.
        one.client.reachable = false
        two.client.reachable = false
        assertIs<EditResult.Done>(one.watering.cancel("w-1", now + 1_000))
        val skipped = assertIs<EditResult.Done>(two.watering.correct(event2.id, SKIPPED, now + 2_000))
        one.client.reachable = true
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(2, two.queue.send(A))

        val (event, schedule) = two.conflicts.forPlant(plant2.id).also { assertEquals(2, it.size) }
        val mineEvent = assertIs<RecordValues.EventValues>(event.mine).event
        val theirsEvent = assertIs<RecordValues.EventValues>(event.theirs).event
        assertEquals(SKIPPED to false, mineEvent.kind to mineEvent.isCanceled)
        assertEquals(COMPLETED to true, theirsEvent.kind to theirsEvent.isCanceled)
        assertEquals(RecordValues.ScheduleValues(7, skipped.nextDueEpochDay), schedule.mine)
        assertEquals(RecordValues.ScheduleValues(7, due), schedule.theirs, "the cancel reopened the watering due that day")

        // The user takes the other device's values for both; device two ends where device one is.
        assertTrue(two.conflicts.resolve(event, ConflictChoice.THEIRS))
        assertTrue(two.conflicts.resolve(schedule, ConflictChoice.THEIRS))
        assertEquals(0, two.queue.count(A))
        assertEquals(NOTHING, two.pull())
        assertEquals(one.picture(), two.picture())
        assertEquals(due, two.schedules.scheduleFor(plant2.id)?.nextDueEpochDay)
        assertNull(two.watering.editableEvent(plant2.id), "a canceled watering cannot be edited, as on device one")
    }

    @Test
    fun aPickThatMeetsAnEvenNewerValueIsANewConflictWithThatValue() = runBlocking {
        val (one, two) = twoDevices()
        val plant1 = one.plant()
        val plant2 = two.plant()
        one.plants.update(plant1.copy(name = "큰 화분"))
        assertEquals(0, one.queue.send(A))
        two.plants.update(plant2.copy(name = "작은 화분"))
        assertEquals(1, two.queue.send(A))
        val first = two.conflicts.forPlant(plant2.id).single()

        // Device one changes the plant again before device two picks.
        one.plants.update(plant1.copy(name = "더 큰 화분"))
        assertEquals(0, one.queue.send(A))
        assertTrue(two.conflicts.resolve(first, ConflictChoice.MINE))
        assertEquals(1, two.queue.send(A), "version 2 is no longer the server's")
        val second = two.conflicts.forPlant(plant2.id).single()
        assertEquals(RecordValues.PlantValues("작은 화분", "거실"), second.mine)
        assertEquals(RecordValues.PlantValues("더 큰 화분", "거실"), second.theirs)
        assertEquals("더 큰 화분", serverRow("plants").text("name"), "nothing was overwritten")

        assertTrue(two.conflicts.resolve(second, ConflictChoice.THEIRS))
        assertEquals(NOTHING, two.pull())
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun twoCompletionsOfOneDayStayWithNoConflictAndDeletingOneDeletesItEverywhere() = runBlocking {
        val (one, two) = twoDevices { schedules.save(WateringSchedule(it.id, 7, due)) }
        val plant1 = one.plant()
        val plant2 = two.plant()

        // SYNC-05: both offline, each completes today's watering; device one comes back first.
        one.client.reachable = false
        two.client.reachable = false
        assertIs<CloseResult.Closed>(one.watering.close(plant1.id, due, COMPLETED, "w-a", now, seoul))
        assertIs<CloseResult.Closed>(two.watering.close(plant2.id, due, COMPLETED, "w-b", now + 5 * 60_000, seoul))
        one.client.reachable = true
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(0, two.queue.send(A), "both moved the schedule to the same date: nothing to choose")
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        val live = server.rowsOf("care_events")
        assertEquals(2, live.size, "two records, neither merged nor dropped")

        // Each device gets the other's record: both show two completions on one day, with the notice.
        assertEquals(NOTHING.copy(written = 1), two.pull())
        assertEquals(NOTHING.copy(written = 1), one.pull())
        assertEquals(one.picture(), two.picture())
        for ((device, plant) in listOf(one to plant1, two to plant2)) {
            val day = device.watering.sameDayCompletionsFor(plant.id).single()
            assertEquals(due, day.epochDay)
            assertEquals(
                listOf(one.serverIdOf("care_events", "w-a"), two.serverIdOf("care_events", "w-b")),
                day.events.map { device.serverIdOf("care_events", it.id) },
            )
            assertEquals(due + 7, device.schedules.scheduleFor(plant.id)?.nextDueEpochDay)
        }

        // "하나 지우기" on device two deletes the later one; the deletion goes out and device one takes it off too.
        val repeat = two.watering.sameDayCompletionsFor(plant2.id).single().repeat
        assertEquals("w-b", repeat.id)
        assertEquals(DeleteRepeatResult.DELETED, two.watering.deleteRepeat(repeat.id))
        assertEquals(DeleteRepeatResult.NOT_A_REPEAT, two.watering.deleteRepeat(two.watering.historyFor(plant2.id).single().id))
        assertEquals(1, two.queue.count(A))
        assertEquals(SyncState.WAITING, two.statuses().anyOfPlant(plant2.id))
        assertEquals(0, two.queue.send(A))
        val deleted = server.received.last().second
        assertEquals("delete", deleted.getValue("op").jsonPrimitive.content)
        assertEquals("1", deleted.getValue("base_version").jsonPrimitive.content)
        assertEquals(1, server.rowsOf("care_events").count { it["deleted_at"] is JsonNull })
        assertEquals(NOTHING.copy(removed = 1), one.pull())
        assertEquals(NOTHING, two.pull())
        assertEquals(one.picture(), two.picture())
        assertEquals(listOf("w-a"), one.watering.historyFor(plant1.id).map { it.id })
        assertEquals(emptyList(), one.watering.sameDayCompletionsFor(plant1.id))
        assertEquals(due + 7, one.schedules.scheduleFor(plant1.id)?.nextDueEpochDay, "the schedule stays")
        assertEquals("w-a", one.watering.editableEvent(plant1.id)?.id, "the one left can still be corrected")
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun twoDevicesEachDeletingOneOfTwoCompletionsOfTheSameMillisecondLeaveTheSameOneEverywhere() = runBlocking {
        val (one, two) = twoDevices { schedules.save(WateringSchedule(it.id, 7, due)) }
        val plant1 = one.plant()
        val plant2 = two.plant()

        // SYNC-05 at the very same millisecond. Each device keeps its own record under "w-…" and the
        // other device's under its server id, so the local ids order the two differently on each.
        one.client.reachable = false
        two.client.reachable = false
        assertIs<CloseResult.Closed>(one.watering.close(plant1.id, due, COMPLETED, "w-a", now, seoul))
        assertIs<CloseResult.Closed>(two.watering.close(plant2.id, due, COMPLETED, "w-b", now, seoul))
        one.client.reachable = true
        two.client.reachable = true
        assertEquals(0, one.queue.send(A))
        assertEquals(0, two.queue.send(A))
        assertEquals(NOTHING.copy(written = 1), one.pull())
        assertEquals(NOTHING.copy(written = 1), two.pull())
        assertEquals(one.picture(), two.picture())
        suspend fun Device.order(plant: Plant) =
            watering.sameDayCompletionsFor(plant.id).single().events.map { serverIdOf("care_events", it.id) }
        val serverIds = one.order(plant1)
        assertEquals(serverIds, two.order(plant2), "both devices list the two in one order")
        assertEquals(serverIds.sorted(), serverIds, "the same instant goes by server id")

        // Both offline, each deletes the record "하나 지우기" names, before it hears of the other's deletion.
        one.client.reachable = false
        two.client.reachable = false
        for ((device, plant) in listOf(one to plant1, two to plant2)) {
            val repeat = device.watering.sameDayCompletionsFor(plant.id).single().repeat
            assertEquals(serverIds.last(), device.serverIdOf("care_events", repeat.id))
            assertEquals(DeleteRepeatResult.DELETED, device.watering.deleteRepeat(repeat.id))
        }
        one.client.reachable = true
        two.client.reachable = true
        assertEquals(0, one.queue.send(A))
        assertEquals(0, two.queue.send(A), "the same row is already deleted there: nothing to choose")
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))

        // One completion is left on the server and on both devices, and it is the same one.
        val events = server.rowsOf("care_events")
        assertEquals(listOf(serverIds.first()), events.filter { it["deleted_at"] is JsonNull }.map { it.text("id") })
        assertEquals(listOf(serverIds.last()), events.filter { it["deleted_at"] !is JsonNull }.map { it.text("id") })
        assertEquals(NOTHING, one.pull())
        assertEquals(NOTHING, two.pull())
        assertEquals(one.picture(), two.picture())
        for ((device, plant) in listOf(one to plant1, two to plant2)) {
            assertEquals(listOf(serverIds.first()), device.watering.historyFor(plant.id).map { device.serverIdOf("care_events", it.id) })
            assertEquals(emptyList(), device.watering.sameDayCompletionsFor(plant.id))
        }
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun aRepeatDeletedBeforeItReachedTheServerIsNeverSentAndOneOnTheWayIsDeletedAfterIt() = runBlocking {
        val (one, two) = twoDevices {
            schedules.save(WateringSchedule(it.id, 7, due))
            assertIs<CloseResult.Closed>(watering.close(it.id, due, COMPLETED, "w-a", now, seoul))
        }
        val plant2 = two.plant()
        val sameDay = { id: String, minutes: Int ->
            WateringEvent(id, plant2.id, COMPLETED, now + minutes * 60_000L, RecordedDate.Fixed(due, "Asia/Seoul"))
        }

        // Saved offline and deleted before it was ever sent: nothing about it reaches the server.
        two.client.reachable = false
        assertTrue(two.watering.record(sameDay("w-b", 5)))
        assertEquals(DeleteRepeatResult.DELETED, two.watering.deleteRepeat("w-b"))
        assertEquals(0, two.queue.count(A))
        assertNull(two.db.syncDao().row("care_events", "w-b"))
        two.client.reachable = true
        val writes = server.received.size
        assertEquals(0, two.queue.send(A))
        assertEquals(writes, server.received.size)

        // Sent, but its answer was lost: the deletion waits for the resend, then deletes on the version it gets.
        assertTrue(two.watering.record(sameDay("w-c", 6)))
        server.loseNextAnswer = true
        assertEquals(1, two.queue.send(A))
        assertEquals(DeleteRepeatResult.DELETED, two.watering.deleteRepeat("w-c"))
        assertEquals(0, two.queue.send(A))
        val sent = server.received.drop(writes).map { it.second.getValue("op").jsonPrimitive.content }
        assertEquals(listOf("upsert", "upsert", "delete"), sent, "the create, its resend, then the delete")
        assertEquals(1, server.rowsOf("care_events").count { it["deleted_at"] is JsonNull })
        assertEquals(NOTHING, one.pull(), "a record deleted on the server never shows up elsewhere")
        assertEquals(one.picture(), two.picture())

        // A repeat whose change waits on a conflict is not deleted until the conflict is resolved.
        assertTrue(two.watering.record(sameDay("w-d", 7)))
        assertEquals(0, two.queue.send(A))
        server.changeElsewhere("care_events", two.serverIdOf("care_events", "w-d"), "corrected_at", "2027-01-12T00:00:00+00:00")
        two.db.write {
            // Device two changes it too and it stays a completion (as a correction back to 완료 leaves it).
            assertEquals(1, two.db.wateringEventDao().correct("w-d", COMPLETED.stored, due + 7, now + 60_000))
            two.db.queueChange(SyncTable.CARE_EVENTS, plant2.id, "w-d")
        }
        assertEquals(1, two.queue.send(A))
        assertEquals(DeleteRepeatResult.WAITS_FOR_CONFLICT, two.watering.deleteRepeat("w-d"))
        assertTrue(two.watering.historyFor(plant2.id).any { it.id == "w-d" })
        assertEquals(1, two.conflicts.forPlant(plant2.id).size)
    }
}
