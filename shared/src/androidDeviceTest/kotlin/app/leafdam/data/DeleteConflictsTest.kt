package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val A = "11111111-1111-1111-1111-111111111111"

private val NOTHING = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

/**
 * Deletion against change between two devices of one account (docs/sync-conflicts.md CF-2, CF-3;
 * SYNC-07, SYNC-08, SYNC-09), each device with its own Room file and session on one server with
 * the rules of sync_write and 20261221150000_delete_conflicts.sql ([FakeSyncServer]). Only the
 * device that syncs later is asked; until it picks, neither side's data is lost; either pick ends
 * the same on both devices and the server, and a record or plant brought back keeps its id.
 */
class DeleteConflictsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..2).map { context.getDatabasePath("delete-conflicts-test-$it.db") }
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()
    private val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() // 2027-01-12 08:00 in Seoul
    private val day = 86_400_000L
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
        val photoFiles = MemoryPhotoFiles()
        val queue = ChangeQueue(db, client, photoFiles) { now }
        val conflicts = SyncConflicts(db)
        val deletes = DeleteConflicts(db)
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

        suspend fun localIdOf(table: String, serverId: String): String = checkNotNull(db.pullDao().localIdOf(table, serverId))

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

    /** Both devices show two completions of today, w-a by device one and the later w-b by device two, all on the server. */
    private suspend fun sameDayPair(): Pair<Device, Device> {
        val (one, two) = twoDevices { schedules.save(WateringSchedule(it.id, 7, due)) }
        one.client.reachable = false
        two.client.reachable = false
        assertIs<CloseResult.Closed>(one.watering.close(one.plant().id, due, COMPLETED, "w-a", now, seoul))
        assertIs<CloseResult.Closed>(two.watering.close(two.plant().id, due, COMPLETED, "w-b", now + 5 * 60_000, seoul))
        one.client.reachable = true
        two.client.reachable = true
        assertEquals(0, one.queue.send(A))
        assertEquals(0, two.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        return one to two
    }

    private fun server(table: String, id: String): JsonObject = checkNotNull(server.rows[table to id])

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.live() = this["deleted_at"] is JsonNull || this["deleted_at"] == null

    private fun liveRows(table: String) = server.rowsOf(table).filter { it.live() }

    // SYNC-07: device one deletes w-b online; device two, offline, corrects it and syncs later.
    private suspend fun changedRecordDeletedElsewhere(choice: DeleteChoice) {
        val (one, two) = sameDayPair()
        val plant1 = one.plant()
        val plant2 = two.plant()
        val wb = two.serverIdOf("care_events", "w-b")
        two.client.reachable = false
        assertIs<EditResult.Done>(two.watering.correct("w-b", SKIPPED, now + 60_000))
        val repeat = one.watering.sameDayCompletionsFor(plant1.id).single().repeat
        assertEquals(wb, one.serverIdOf("care_events", repeat.id), "하나 지우기 on device one names w-b")
        assertEquals(DeleteRepeatResult.DELETED, one.watering.deleteRepeat(repeat.id))
        assertEquals(0, one.queue.send(A))
        assertEquals("2", server("care_events", wb).text("server_version"))
        two.client.reachable = true
        assertEquals(1, two.queue.send(A), "the change of a deleted record waits for the user")

        // Only device two is asked, with its own value; it is not an edit conflict.
        assertEquals(emptyList(), one.deletes.forPlant(plant1.id))
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_RECORD, conflict.kind)
        assertEquals("몬스테라", conflict.plantName)
        assertEquals(SKIPPED, assertIs<RecordValues.EventValues>(conflict.values).event.kind)

        // Until the pick neither the deletion nor the change wins: device two keeps its value marked 충돌.
        assertEquals(NOTHING.copy(heldBack = 1), two.pull())
        assertEquals(SKIPPED, two.watering.historyFor(plant2.id).single { it.id == "w-b" }.kind)
        assertEquals(SyncState.CONFLICT, two.statuses().event("w-b"))
        assertTrue(!server("care_events", wb).live(), "the server keeps the tombstone")

        val writes = server.received.size
        assertEquals(emptyList(), two.deletes.resolve(conflict, choice))
        assertNull(two.deletes.resolve(conflict, choice), "a pick from a screen no longer current changes nothing")
        assertEquals(0, two.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
        val row = server("care_events", wb)
        if (choice == DeleteChoice.DELETE) {
            // 5a: the tombstone stays; device two takes the record off and sends nothing.
            assertEquals(writes, server.received.size)
            assertTrue(!row.live())
            assertTrue(two.watering.historyFor(plant2.id).none { it.id == "w-b" })
            assertEquals(listOf("w-a"), one.watering.historyFor(plant1.id).map { it.id })
        } else {
            // 5b: the corrected record comes back with the same id on the tombstone's version.
            val (_, request) = server.received.last()
            assertEquals(wb, request.getValue("row_data").jsonObject.text("id"))
            assertEquals("2", request.text("base_version"))
            assertTrue(row.live())
            assertEquals(listOf("3", "skipped"), listOf(row.text("server_version"), row.text("kind")))
            val back = one.watering.historyFor(plant1.id).single { one.serverIdOf("care_events", it.id) == wb }
            assertEquals(SKIPPED, back.kind)
            assertEquals(1, liveRows("care_events").count { it.text("id") == wb }, "no copy under a new id")
        }
    }

    @Test
    fun sync07KeepingTheDeletionTakesTheChangedRecordOffTheLaterDevice() = runBlocking { changedRecordDeletedElsewhere(DeleteChoice.DELETE) }

    @Test
    fun sync07BringingTheRecordBackKeepsItsIdAndTheChange() = runBlocking { changedRecordDeletedElsewhere(DeleteChoice.KEEP) }

    // SYNC-08: device one corrects w-b online; device two, offline, deletes it and syncs later.
    private suspend fun deletedRecordChangedElsewhere(choice: DeleteChoice) {
        val (one, two) = sameDayPair()
        val plant1 = one.plant()
        val plant2 = two.plant()
        val wa = one.serverIdOf("care_events", "w-a")
        val wb = two.serverIdOf("care_events", "w-b")
        two.client.reachable = false
        assertEquals(DeleteRepeatResult.DELETED, two.watering.deleteRepeat("w-b"))
        val wbOnOne = one.localIdOf("care_events", wb)
        assertEquals(wbOnOne, one.watering.editableEvent(plant1.id)?.id)
        assertIs<EditResult.Done>(one.watering.correct(wbOnOne, SKIPPED, now + 60_000))
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(1, two.queue.send(A), "the deletion waits for the user")

        assertEquals(emptyList(), one.deletes.forPlant(plant1.id))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.DELETED_CHANGED_RECORD, conflict.kind)
        assertEquals(SKIPPED, assertIs<RecordValues.EventValues>(conflict.values).event.kind, "the other device's latest content")
        assertTrue(server("care_events", wb).live(), "the other device's change is not deleted without the user")
        two.pull()
        assertTrue(two.watering.historyFor(plant2.id).none { it.id == "w-b" }, "deleted here until the pick")

        val writes = server.received.size
        assertEquals(emptyList(), two.deletes.resolve(conflict, choice))
        assertEquals(0, two.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
        val row = server("care_events", wb)
        if (choice == DeleteChoice.DELETE) {
            // 5a: the deletion goes again on version 2 and is a tombstone at 3 everywhere.
            val (_, request) = server.received.last()
            assertEquals(listOf("delete", "2"), listOf(request.text("op"), request.text("base_version")))
            assertEquals(listOf("3", "false"), listOf(row.text("server_version"), row.live().toString()))
            assertEquals(listOf(wa), two.watering.historyFor(plant2.id).map { two.serverIdOf("care_events", it.id) })
        } else {
            // 5b: device two shows the other device's record again; nothing is sent.
            assertEquals(writes, server.received.size)
            assertEquals("2", row.text("server_version"))
            assertEquals(SKIPPED, two.watering.historyFor(plant2.id).single { it.id == "w-b" }.kind)
        }
    }

    @Test
    fun sync08DeletingAnywayDeletesTheOtherDevicesVersionEverywhere() = runBlocking { deletedRecordChangedElsewhere(DeleteChoice.DELETE) }

    @Test
    fun sync08CancellingTheDeletionShowsTheOtherDevicesChange() = runBlocking { deletedRecordChangedElsewhere(DeleteChoice.KEEP) }

    // SYNC-09: P1 with E1 (completion 3 days ago), E2 (snooze yesterday), a schedule and a growth note;
    // device one deletes P1 online, device two, offline, records E9 and syncs later.
    private suspend fun recordUnderPlantDeletedElsewhere(choice: DeleteChoice) {
        val (one, two) = twoDevices {
            schedules.save(WateringSchedule(it.id, 7, due))
            assertTrue(watering.record(WateringEvent("w-1", it.id, COMPLETED, now - 3 * day, RecordedDate.Fixed(due - 3, "Asia/Seoul"))))
            assertTrue(watering.record(WateringEvent("w-2", it.id, SNOOZED, now - day, RecordedDate.Fixed(due - 1, "Asia/Seoul"))))
            assertIs<GrowthSaveResult.Saved>(growth.save("g-1", it.id, due - 2, "새 잎", null, now - 2 * day))
        }
        val plantId = one.serverIdOf("plants", one.plant().id.toString())
        val e1 = one.serverIdOf("care_events", "w-1")
        val e2 = one.serverIdOf("care_events", "w-2")
        val plant2 = two.plant()
        two.client.reachable = false
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(emptyList(), one.plants.getAll())
        assertEquals(1, one.queue.count(A), "a plant deletion counts once")
        assertEquals(0, one.queue.send(A))
        assertEquals(emptyList(), liveRows("plants") + liveRows("care_events") + liveRows("watering_schedules") + liveRows("growth_records"))

        assertIs<CloseResult.Closed>(two.watering.close(plant2.id, due, COMPLETED, "w-9", now, seoul))
        two.client.reachable = true
        assertEquals(2, two.queue.send(A), "the new record and the schedule it moved wait")
        val e9 = two.serverIdOf("care_events", "w-9")
        assertNull(server.rows["care_events" to e9], "no orphan record under the deleted plant")

        // Device two is asked once for the plant; device one is not asked.
        assertEquals(emptyList(), one.deletes.deletedPlants())
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
        assertEquals("몬스테라" to 2, conflict.plantName to conflict.records)

        // Until the pick device two keeps the plant with E1, E2 and E9; a pull takes nothing off.
        val before = two.picture()
        assertEquals(NOTHING.copy(heldBack = 1), two.pull())
        assertEquals(before, two.picture())
        assertEquals(3, two.watering.historyFor(plant2.id).size)

        // Another partition shown on device two: nothing to pick there.
        AccountPartitions(two.db).show(Partition.Guest)
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id))
        assertNull(two.deletes.resolve(conflict, choice))
        AccountPartitions(two.db).signedIn(A)

        val writes = server.received.size
        assertEquals(emptyList(), two.deletes.resolve(conflict, choice))
        assertEquals(0, two.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
        if (choice == DeleteChoice.DELETE) {
            // 5a: the plant stays deleted; E1, E2 and E9 are nowhere live, and nothing is sent.
            assertEquals(writes, server.received.size)
            assertEquals(emptyList(), two.plants.getAll())
            assertEquals(emptyList(), liveRows("plants") + liveRows("care_events") + liveRows("watering_schedules") + liveRows("growth_records"))
            assertNull(server.rows["care_events" to e9])
        } else {
            // 5b: the plant comes back with the same id and its records E1, E2 (same ids, same content) and E9.
            assertEquals(listOf(plantId), liveRows("plants").map { it.text("id") })
            assertEquals(listOf(e1, e2, e9).sorted(), liveRows("care_events").map { it.text("id") }.sorted())
            assertEquals(1, liveRows("watering_schedules").size)
            assertEquals(1, liveRows("growth_records").size)
            assertEquals(plantId, one.serverIdOf("plants", one.plant().id.toString()))
            val history = one.watering.historyFor(one.plant().id)
            assertEquals(listOf(e1, e2, e9), history.map { one.serverIdOf("care_events", it.id) })
            assertEquals(listOf(COMPLETED, SNOOZED, COMPLETED), history.map { it.kind })
            assertEquals("새 잎", one.growth.recordsFor(one.plant().id).single().memo)
        }
    }

    @Test
    fun sync09KeepingThePlantDeletedDropsTheRecordEverywhere() = runBlocking { recordUnderPlantDeletedElsewhere(DeleteChoice.DELETE) }

    @Test
    fun sync09BringingThePlantBackRestoresItsHistoryAndTheNewRecord() = runBlocking { recordUnderPlantDeletedElsewhere(DeleteChoice.KEEP) }

    @Test
    fun aPlantDeletionCarriesItsRecordsAndTakesThemOffEveryDevice() = runBlocking {
        val (one, two) = twoDevices {
            schedules.save(WateringSchedule(it.id, 7, due))
            assertIs<CloseResult.Closed>(watering.close(it.id, due, COMPLETED, "w-1", now, seoul))
            assertIs<GrowthSaveResult.Saved>(growth.save("g-1", it.id, due, "흙 마름", null, now))
        }
        val plant1 = one.plant()
        val known = listOf("watering_schedules" to plant1.id.toString(), "care_events" to "w-1", "growth_records" to "g-1")
            .associate { (table, local) -> table to (one.serverIdOf(table, local) to one.db.syncDao().row(table, local)?.serverVersion) }
        val writes = server.received.size
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant1.id))
        assertEquals(PlantDeleteResult.NotFound, one.plants.delete(plant1.id))
        assertEquals(0, one.queue.send(A))

        // One request: the plant's deletion, carrying every record with the version this device knew.
        val sent = server.received.drop(writes)
        assertEquals(1, sent.size)
        val request = sent.single().second
        assertEquals(listOf("plants", "delete"), listOf(request.text("table_name"), request.text("op")))
        val children = request.getValue("children").jsonObject
        for ((table, idAndVersion) in known) {
            assertEquals(idAndVersion.second.toString(), children.getValue(table).jsonObject.getValue(idAndVersion.first).jsonPrimitive.content)
        }
        assertEquals(emptyList(), liveRows("plants") + liveRows("care_events") + liveRows("watering_schedules") + liveRows("growth_records"))
        val tombstones = listOf("plants", "care_events", "watering_schedules", "growth_records").flatMap { server.rowsOf(it) }
        assertEquals(1, tombstones.map { it.text("deleted_at") }.distinct().size, "deleted together")

        // This device forgot the rows; the other device takes the plant off with everything under it.
        assertEquals(0, one.queue.count(A))
        assertEquals(NOTHING.copy(removed = 1), two.pull())
        assertEquals(emptyList(), two.plants.getAll())
        assertEquals(NOTHING, one.pull())
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun aPlantWithoutAnAccountIsDeletedHereOnly() = runBlocking {
        val device = Device(1)
        val plant = device.plants.add("스투키")
        device.schedules.save(WateringSchedule(plant.id, 7, due))
        assertIs<PlantDeleteResult.Deleted>(device.plants.delete(plant.id))
        assertEquals(emptyList(), device.plants.getAll())
        assertNull(device.schedules.scheduleFor(plant.id))
        assertEquals(emptyList(), device.db.syncDao().itemsUnder(plant.id))
        assertNull(device.db.syncDao().row("plants", plant.id.toString()))
    }

    @Test
    fun bothDevicesDeletingThePlantIsNoConflict() = runBlocking {
        val (one, two) = twoDevices { schedules.save(WateringSchedule(it.id, 7, due)) }
        two.client.reachable = false
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertIs<PlantDeleteResult.Deleted>(two.plants.delete(two.plant().id))
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(0, two.queue.send(A), "already deleted there: nothing to choose")
        assertEquals(emptyList(), two.deletes.deletedPlants())
        assertEquals(0, two.queue.count(A))
        assertEquals(NOTHING, two.pull())
    }

    // My plant deletion against the other device's change: device one deletes P1 offline, device two waters it online.
    private suspend fun deletedPlantChangedElsewhere(choice: DeleteChoice) {
        val (one, two) = twoDevices {
            schedules.save(WateringSchedule(it.id, 7, due - 7))
            assertIs<CloseResult.Closed>(watering.close(it.id, due - 7, COMPLETED, "w-1", now - 7 * day, seoul))
        }
        val plant1 = one.plant()
        val plantId = one.serverIdOf("plants", plant1.id.toString())
        val plant2 = two.plant()
        one.client.reachable = false
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant1.id))
        assertIs<CloseResult.Closed>(two.watering.close(plant2.id, due, COMPLETED, "w-9", now, seoul))
        assertEquals(0, two.queue.send(A))
        one.client.reachable = true
        assertEquals(1, one.queue.send(A), "the deletion waits for the user")
        assertTrue(liveRows("care_events").any { it.text("id") == two.serverIdOf("care_events", "w-9") }, "nothing deleted without the user")

        // Device one is asked (the plant is gone from its list, so the home screen shows it); device two is not.
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id))
        val conflict = one.deletes.deletedPlants().single()
        assertEquals(DeleteConflictKind.DELETED_CHANGED_PLANT, conflict.kind)
        assertEquals("몬스테라" to 3, conflict.plantName to conflict.records, "the schedule and both records")
        assertEquals(listOf(conflict.items), one.deletes.forPlant(plant1.id).map { it.items })
        assertEquals(NOTHING, one.pull(), "nothing of the plant comes back before the pick")
        assertEquals(emptyList(), one.plants.getAll())

        val writes = server.received.size
        assertEquals(emptyList(), one.deletes.resolve(conflict, choice))
        assertNull(one.deletes.resolve(conflict, choice))
        assertEquals(0, one.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
        if (choice == DeleteChoice.DELETE) {
            // 그래도 삭제: the deletion goes again carrying what the server has now, and the plant is gone everywhere.
            assertEquals(writes + 1, server.received.size)
            assertEquals(emptyList(), two.plants.getAll())
            assertEquals(emptyList(), liveRows("plants") + liveRows("care_events") + liveRows("watering_schedules"))
        } else {
            // 삭제 취소: device one shows the plant again as the server has it, with the same id; nothing is sent.
            assertEquals(writes, server.received.size)
            assertEquals(plantId, one.serverIdOf("plants", one.plant().id.toString()))
            assertEquals(2, one.watering.historyFor(one.plant().id).size)
            assertTrue(liveRows("plants").isNotEmpty())
        }
    }

    @Test
    fun deletingAPlantChangedElsewhereAnywayDeletesItEverywhere() = runBlocking { deletedPlantChangedElsewhere(DeleteChoice.DELETE) }

    @Test
    fun cancellingTheDeletionOfAPlantChangedElsewhereBringsItBackHere() = runBlocking { deletedPlantChangedElsewhere(DeleteChoice.KEEP) }

    @Test
    fun changesStillOnTheWayGoBeforeThePlantDeletion() = runBlocking {
        val (one, two) = twoDevices()
        val plant1 = one.plant()
        val plant2 = two.plant()

        // A growth note reaches the server but its answer is lost; the plant is deleted before the resend.
        assertIs<GrowthSaveResult.Saved>(one.growth.save("g-1", plant1.id, due, "흙 마름", null, now))
        server.loseNextAnswer = true
        assertEquals(1, one.queue.send(A))
        // A rename is refused for now (sent, so it will go again as it is), and another device renames the plant meanwhile.
        one.plants.update(plant1.copy(name = "큰 화분"))
        server.failWith = 500
        assertEquals(2, one.queue.send(A))
        server.failWith = null
        two.plants.update(plant2.copy(name = "작은 화분"))
        assertEquals(0, two.queue.send(A))
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant1.id))
        assertEquals(1, one.queue.send(A))

        // The note's resend and the rename went first; the rename met the other name and was set
        // aside without a conflict of its own; the plant's deletion carried the note's version and
        // the old plant version, so the user is asked about the plant.
        val ops = server.received.takeLast(3).map { it.second.text("table_name") + " " + it.second.text("op") }
        assertEquals(listOf("growth_records upsert", "plants upsert", "plants delete"), ops)
        val children = server.received.last().second.getValue("children").jsonObject
        assertEquals("1", children.getValue("growth_records").jsonObject.values.single().jsonPrimitive.content)
        val conflict = one.deletes.deletedPlants().single()
        assertEquals("작은 화분" to 1, conflict.plantName to conflict.records)
        val waiting = one.db.syncDao().itemsUnder(plant1.id).map { it.table to it.op }
        assertEquals(listOf("growth_records" to "delete", "plants" to "delete"), waiting, "the rename went; the deletion carries the note")
        assertEquals("작은 화분", liveRows("plants").single().text("name"))
    }

    @Test
    fun aPlantBroughtBackComesWithItsPhotoOnEveryDevice() = runBlocking {
        val jpeg = ByteArray(3_000) { (it % 251).toByte() }
        val (one, two) = twoDevices {
            photoFiles.files["p-1"] = jpeg
            val photo = GrowthPhoto("p-1", "content://media/picker/0/p-1", "image/jpeg", jpeg.size.toLong(), now)
            assertIs<GrowthSaveResult.Saved>(growth.save("g-1", it.id, due, "새 잎", photo, now))
        }
        assertEquals(1, two.queue.fetchPhotos(A))
        val photoId = one.serverIdOf("growth_photos", "p-1")
        val objectPath = "$A/$photoId"
        val plant1 = one.plant()

        // Device two deletes the plant; the server marks the photo deleted with it and keeps its object.
        one.client.reachable = false
        val deleted = assertIs<PlantDeleteResult.Deleted>(two.plants.delete(two.plant().id))
        assertEquals(1, deleted.photoIds.size, "the caller deletes the photo's file")
        deleted.photoIds.forEach { two.photoFiles.files.remove(it) }
        assertEquals(0, two.queue.send(A))
        assertTrue(liveServerPhotos().isEmpty())
        assertTrue(objectPath in server.objects, "the object stays for bringing the plant back")

        // Device one, offline, changes the note; it comes back later and keeps its photo until it picks.
        assertIs<GrowthSaveResult.Saved>(one.growth.save("g-1", plant1.id, due, "새 잎 두 장", one.growth.recordsFor(plant1.id).single().photo, now))
        one.client.reachable = true
        assertEquals(1, one.queue.send(A))
        one.pull()
        assertTrue(one.growth.recordsFor(plant1.id).single().photo != null)
        val conflict = one.deletes.forPlant(plant1.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
        assertEquals(emptyList(), one.deletes.resolve(conflict, DeleteChoice.KEEP))
        assertEquals(0, one.queue.send(A))

        // The photo is live again with the same id; device two gets the plant, the note and the photo's file back.
        assertEquals(listOf(photoId), liveServerPhotos().map { it.text("id") })
        two.pull()
        assertEquals(1, two.queue.fetchPhotos(A))
        val back = two.growth.recordsFor(two.plant().id).single()
        assertEquals("새 잎 두 장", back.memo)
        assertEquals(photoId, two.serverIdOf("growth_photos", checkNotNull(back.photo).id))
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun aPhotoUploadRefusedForGoodDoesNotHoldBackThePlantsDeletion() = runBlocking {
        val (one, _) = twoDevices()
        val plant = one.plant()
        // No file behind the photo: the upload is refused for good and waits for the user.
        val photo = GrowthPhoto("p-gone", "content://media/picker/0/p-gone", "image/jpeg", 10, now)
        assertIs<GrowthSaveResult.Saved>(one.growth.save("g-1", plant.id, due, "새 잎", photo, now))
        assertEquals(1, one.queue.send(A))
        assertEquals(SyncState.REJECTED, one.statuses().photo("p-gone")?.state)

        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant.id))
        assertEquals(0, one.queue.send(A))
        assertEquals(emptyList(), liveRows("plants") + liveRows("growth_records"))
        assertEquals(emptyList(), one.db.syncDao().itemsUnder(plant.id))
    }

    @Test
    fun aPhotoThatLostToAnotherDevicesPhotoDoesNotHoldBackThePlantsDeletion() = runBlocking {
        val jpeg = ByteArray(2_000) { (it % 251).toByte() }
        val one = Device(1)
        one.signIn(A)
        val plant = one.plants.add("몬스테라", "거실")
        one.photoFiles.files["p-1"] = jpeg
        val photo = GrowthPhoto("p-1", "content://media/picker/0/p-1", "image/jpeg", jpeg.size.toLong(), now)
        assertIs<GrowthSaveResult.Saved>(one.growth.save("g-1", plant.id, due, "새 잎", photo, now))
        // The note goes up without its photo; device two puts its own photo on the note first.
        server.uploadsFail = true
        assertEquals(1, one.queue.send(A))
        server.uploadsFail = false
        val two = Device(2)
        two.signIn(A)
        two.pull()
        val note = two.growth.recordsFor(two.plant().id).single()
        two.photoFiles.files["p-9"] = jpeg
        val other = GrowthPhoto("p-9", "content://media/picker/0/p-9", "image/jpeg", jpeg.size.toLong(), now)
        assertIs<GrowthSaveResult.Saved>(two.growth.save(note.id, two.plant().id, due, note.memo, other, now))
        assertEquals(0, two.queue.send(A))
        assertEquals(1, one.queue.send(A))
        assertEquals(SyncState.CONFLICT, one.statuses().photo("p-1")?.state, "no screen picks this one")

        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant.id))
        // Device two changed the note when it put its photo on it: the deletion is held until device one picks.
        assertEquals(1, one.queue.send(A))
        val held = one.deletes.deletedPlants().single()
        assertEquals(DeleteConflictKind.DELETED_CHANGED_PLANT, held.kind)
        assertEquals(emptyList(), one.deletes.resolve(held, DeleteChoice.DELETE))
        assertEquals(0, one.queue.send(A))
        assertEquals(emptyList(), liveRows("plants") + liveRows("growth_records") + liveServerPhotos())
        assertEquals(NOTHING.copy(removed = 1, droppedPhotoIds = listOf("p-9")), two.pull(), "device two drops its photo's file too")
    }

    private fun liveServerPhotos() = server.rowsOf("growth_photos").filter { it.live() }

    /** How many writes of photo [id] (its server id) reached the server. */
    private fun photoWrites(id: String) = server.received.count { (_, request) ->
        request.text("table_name") == "growth_photos" && request.getValue("row_data").jsonObject.text("id") == id
    }

    /**
     * Device one saves note g-1 with photo p-1; the file goes up but the metadata gets a 503, so the
     * request stays as sent, to go again. Then [putOtherPhoto] puts another photo of the account on
     * the note (the note's server id) before device one sends again. Returns device one, its plant
     * and p-1's server id.
     */
    private suspend fun photoToGoAgain(putOtherPhoto: suspend (note: String) -> Unit): Triple<Device, Plant, String> {
        val jpeg = ByteArray(2_000) { (it % 251).toByte() }
        val one = Device(1)
        one.signIn(A)
        val plant = one.plants.add("몬스테라", "거실")
        one.photoFiles.files["p-1"] = jpeg
        val photo = GrowthPhoto("p-1", "content://media/picker/0/p-1", "image/jpeg", jpeg.size.toLong(), now)
        assertIs<GrowthSaveResult.Saved>(one.growth.save("g-1", plant.id, due, "새 잎", photo, now))
        server.failPhotoWritesWith = 503
        assertEquals(1, one.queue.send(A))
        server.failPhotoWritesWith = null
        val photoId = one.serverIdOf("growth_photos", "p-1")
        assertTrue("$A/$photoId" in server.objects, "the file went up")
        assertEquals(SyncState.FAILED, one.statuses().photo("p-1")?.state)
        assertEquals(0, photoWrites(photoId))
        putOtherPhoto(one.serverIdOf("growth_records", "g-1"))
        return Triple(one, plant, photoId)
    }

    @Test
    fun aPhotoSentAgainAfterThePlantIsDeletedThatLosesToAnotherDevicesPhotoLetsTheUserPickTheDeletion() = runBlocking {
        val jpeg = ByteArray(2_000) { (it % 251).toByte() }
        val two = Device(2)
        val (one, plant, photoId) = photoToGoAgain {
            // Device two puts its own photo on the note, which changes the note.
            two.signIn(A)
            two.pull()
            val note = two.growth.recordsFor(two.plant().id).single()
            two.photoFiles.files["p-9"] = jpeg
            val other = GrowthPhoto("p-9", "content://media/picker/0/p-9", "image/jpeg", jpeg.size.toLong(), now)
            assertIs<GrowthSaveResult.Saved>(two.growth.save(note.id, two.plant().id, due, note.memo, other, now))
            assertEquals(0, two.queue.send(A))
        }

        // Device one deletes the plant before its photo goes again; the photo then gets 409.
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant.id))
        assertEquals(1, one.queue.send(A))
        assertEquals(1, photoWrites(photoId), "the photo went again")
        assertNull(one.statuses().photo("p-1"), "the photo does not wait for a pick no screen offers")
        // The plant's deletion went and is held: device two changed the note. Device one picks on its home screen.
        val held = one.deletes.deletedPlants().single()
        assertEquals(DeleteConflictKind.DELETED_CHANGED_PLANT, held.kind)
        assertEquals(1, liveRows("plants").size)
        assertEquals(emptyList(), one.deletes.resolve(held, DeleteChoice.DELETE))
        assertEquals(0, one.queue.send(A))
        assertEquals(emptyList(), liveRows("plants") + liveRows("growth_records") + liveServerPhotos())
        assertEquals(NOTHING.copy(removed = 1, droppedPhotoIds = listOf("p-9")), two.pull())
        assertNull(one.db.syncDao().row("growth_photos", "p-1"))
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    @Test
    fun aPhotoSentAgainAfterThePlantIsDeletedThatLosesToAnotherDevicesPhotoLetsTheDeletionApply() = runBlocking {
        val other = "c0ffee00-0000-4000-8000-000000000009"
        val (one, plant, photoId) = photoToGoAgain { note ->
            // Another device's photo goes on the note with no change of the note (its metadata alone).
            server.photoFromBefore(A, other, note, "$A/$other", ByteArray(1_000))
        }
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant.id))
        assertEquals(0, one.queue.send(A))
        assertEquals(1, photoWrites(photoId), "the photo went again")
        // The server deleted the plant with its note and the other device's photo; nothing waits here.
        assertEquals(emptyList(), liveRows("plants") + liveRows("growth_records") + liveServerPhotos())
        assertTrue(!server("growth_photos", other).live())
        assertEquals(emptyList(), one.deletes.deletedPlants())
        assertEquals(emptyList(), one.db.syncDao().itemsUnder(plant.id))
        assertNull(one.db.syncDao().row("growth_photos", "p-1"))
    }

    @Test
    fun aPlantWithARecordWaitingOnAConflictIsNotDeleted() = runBlocking {
        val (one, two) = twoDevices()
        one.plants.update(one.plant().copy(name = "큰 화분"))
        assertEquals(0, one.queue.send(A))
        two.plants.update(two.plant().copy(name = "작은 화분"))
        assertEquals(1, two.queue.send(A))
        assertEquals(PlantDeleteResult.WaitsForConflict, two.plants.delete(two.plant().id))
        assertEquals("작은 화분", two.plant().name)
        assertEquals(1, two.conflicts.forPlant(two.plant().id).size)
    }

    @Test
    fun aRecordDeletedOnItsOwnBeforeThePlantStaysDeletedWhenThePlantComesBack() = runBlocking {
        val (one, two) = sameDayPair()
        val plant2 = two.plant()
        val wa = one.serverIdOf("care_events", "w-a")
        val wb = two.serverIdOf("care_events", "w-b")
        // Device one deletes w-b on its own, then the whole plant; device two, offline, corrects w-b.
        two.client.reachable = false
        assertIs<EditResult.Done>(two.watering.correct("w-b", SKIPPED, now + 60_000))
        val repeat = one.watering.sameDayCompletionsFor(one.plant().id).single().repeat
        assertEquals(DeleteRepeatResult.DELETED, one.watering.deleteRepeat(repeat.id))
        assertEquals(0, one.queue.send(A))
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(2, two.queue.send(A))

        // Bringing the plant back brings w-a back, not w-b: device two is then asked about w-b (SYNC-07).
        val plant = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, plant.kind)
        assertEquals(emptyList(), two.deletes.resolve(plant, DeleteChoice.KEEP))
        assertEquals(1, two.queue.send(A))
        val record = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_RECORD, record.kind)
        assertTrue(!server("care_events", wb).live())
        assertEquals(emptyList(), two.deletes.resolve(record, DeleteChoice.DELETE))
        assertEquals(0, two.queue.send(A))
        one.pull()
        two.pull()
        assertEquals(one.picture(), two.picture())
        assertNotEquals(emptyList(), one.plants.getAll())
        assertEquals(listOf(wa), liveRows("care_events").map { it.text("id") })
    }
}
