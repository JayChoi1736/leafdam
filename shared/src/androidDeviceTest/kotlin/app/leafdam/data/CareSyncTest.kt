package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
 * Fertilizing and repotting between two devices of one account (docs/care-schedules.md), each with
 * its own Room file and session on one server with the rules of sync_write and
 * 20261221210000_care_schedules.sql ([FakeSyncServer]): the same queue, pull, conflict (CF-1),
 * same-day (CF-4) and deletion (CF-3) rules as watering.
 */
class CareSyncTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..3).map { context.getDatabasePath("care-sync-test-$it.db") }
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()
    private val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() // 2027-01-12 08:00 in Seoul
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
        val deletes = DeleteConflicts(db)
        val plants = PlantRepository(db)
        val care = CareRepository(db)

        suspend fun signIn(userId: String) {
            client.session = userId
            AccountPartitions(db).signedIn(userId)
        }

        suspend fun pull(): PullResult = checkNotNull(queue.pull(A)) { "the server was not read" }

        suspend fun plant(): Plant = plants.getAll().single()

        suspend fun serverIdOf(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId

        /** What this device shows of care, by server id so two devices compare. */
        suspend fun picture(): List<String> = buildList {
            for (plant in plants.getAll()) {
                val plantId = serverIdOf("plants", plant.id.toString())
                add("plant $plantId ${plant.name}")
                care.schedules().filter { it.plantId == plant.id }.forEach {
                    add("${it.type} of $plantId: ${it.intervalDays} ${it.nextDueEpochDay}")
                }
                care.historyFor(plant.id).forEach {
                    add("completion ${serverIdOf("care_completions", it.id)} of $plantId: ${it.copy(id = "", plantId = 0)}")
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

    private fun liveRows(table: String): List<JsonObject> = server.rowsOf(table).filter { it["deleted_at"] is JsonNull }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun schedulesAndHistoryReachTheOtherDeviceAndATombstoneTakesAnEntryOff() = runBlocking {
        val (one, two) = twoDevices {
            care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due))
            care.saveSchedule(CareSchedule(it.id, CareType.REPOTTING, 365, due + 100))
            assertIs<CareCloseResult.Closed>(care.complete(it.id, CareType.FERTILIZING, due, "c-1", now, seoul))
        }
        val plant1 = one.plant()
        val plant2 = two.plant()
        val plantId = one.serverIdOf("plants", plant1.id.toString())

        // The server has one row per table, the schedules keyed by the plant's server id as watering's is.
        assertEquals(plantId, liveRows("fertilizing_schedules").single().text("id"))
        assertEquals(plantId, liveRows("repotting_schedules").single().text("id"))
        assertEquals(
            listOf("fertilizing", "2027-01-12", "Asia/Seoul", "2027-01-12", "2027-02-11"),
            liveRows("care_completions").single().let {
                listOf(it.text("care_type"), it.text("recorded_on"), it.text("recorded_zone_id"), it.text("closed_due_on"), it.text("due_after_on"))
            },
        )
        assertEquals(due + 30, two.care.scheduleFor(plant2.id, CareType.FERTILIZING)?.nextDueEpochDay)
        assertEquals(1, two.care.historyFor(plant2.id).size)

        // Device two cancels the completion; device one gets the canceled row and the reopened date.
        val pulled = two.care.historyFor(plant2.id).single()
        assertEquals(EditResult.Done(due), two.care.cancel(pulled.id, now + 60_000))
        assertEquals(0, two.queue.send(A))
        assertEquals(NOTHING.copy(written = 2), one.pull())
        assertEquals(due, one.care.scheduleFor(plant1.id, CareType.FERTILIZING)?.nextDueEpochDay)
        assertEquals(now + 60_000, one.care.historyFor(plant1.id).single().canceledAtEpochMillis)
        assertEquals(one.picture(), two.picture())

        // Another device deleted the entry and the repotting schedule: both go here, the rest stays.
        server.deleteElsewhere("care_completions", one.serverIdOf("care_completions", "c-1"))
        server.deleteElsewhere("repotting_schedules", plantId)
        assertEquals(NOTHING.copy(removed = 2), one.pull())
        assertEquals(emptyList(), one.care.historyFor(plant1.id))
        assertNull(one.care.scheduleFor(plant1.id, CareType.REPOTTING))
        assertEquals(CareSchedule(plant1.id, CareType.FERTILIZING, 30, due), one.care.scheduleFor(plant1.id, CareType.FERTILIZING))
        assertEquals(NOTHING.copy(removed = 2), two.pull())
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun aCareScheduleChangedOnBothDevicesIsAConflictOfTheWholeSchedule() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.REPOTTING, 365, due)) }
        val plant1 = one.plant()
        val plant2 = two.plant()
        one.client.reachable = false
        two.client.reachable = false
        one.care.saveSchedule(CareSchedule(plant1.id, CareType.REPOTTING, 730, due + 30))
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 180, due))
        one.client.reachable = true
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(1, two.queue.send(A), "the later device waits for the user")

        val conflict = two.conflicts.forPlant(plant2.id).single()
        assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 180, due), conflict.mine)
        assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 730, due + 30), conflict.theirs)
        assertEquals(SyncState.CONFLICT, two.db.syncStatuses().first().careSchedule(plant2.id, CareType.REPOTTING))
        assertEquals(NOTHING.copy(heldBack = 1), two.pull(), "the pull does not overwrite it")
        assertEquals(180, two.care.scheduleFor(plant2.id, CareType.REPOTTING)?.intervalDays)

        // Keeping this device's schedule sends it whole on the server's version.
        assertTrue(two.conflicts.resolve(conflict, ConflictChoice.MINE))
        assertEquals(0, two.queue.send(A))
        assertEquals(listOf("180", "2027-01-12", "3"), liveRows("repotting_schedules").single().let {
            listOf(it.text("interval_days"), it.text("next_due_on"), it.text("server_version"))
        })
        assertEquals(NOTHING.copy(written = 1), one.pull())
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun twoCompletionsOfOneDayStayAndDeletingOneDeletesItEverywhere() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plant1 = one.plant()
        val plant2 = two.plant()
        one.client.reachable = false
        two.client.reachable = false
        assertIs<CareCloseResult.Closed>(one.care.complete(plant1.id, CareType.FERTILIZING, due, "c-a", now, seoul))
        assertIs<CareCloseResult.Closed>(two.care.complete(plant2.id, CareType.FERTILIZING, due, "c-b", now + 5 * 60_000, seoul))
        one.client.reachable = true
        assertEquals(0, one.queue.send(A))
        two.client.reachable = true
        assertEquals(0, two.queue.send(A), "both moved the schedule to the same date: nothing to choose")
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id))
        assertEquals(2, liveRows("care_completions").size)

        assertEquals(NOTHING.copy(written = 1), two.pull())
        assertEquals(NOTHING.copy(written = 1), one.pull())
        assertEquals(one.picture(), two.picture())
        for ((device, plant) in listOf(one to plant1, two to plant2)) {
            val day = device.care.sameDayFor(plant.id).single()
            assertEquals(CareType.FERTILIZING to due, day.type to day.epochDay)
            assertEquals(
                listOf(one.serverIdOf("care_completions", "c-a"), two.serverIdOf("care_completions", "c-b")),
                day.completions.map { device.serverIdOf("care_completions", it.id) },
            )
        }

        val repeat = two.care.sameDayFor(plant2.id).single().repeat
        assertEquals("c-b", repeat.id)
        assertEquals(DeleteRepeatResult.DELETED, two.care.deleteRepeat(repeat.id))
        assertEquals(DeleteRepeatResult.NOT_A_REPEAT, two.care.deleteRepeat(two.care.historyFor(plant2.id).single().id))
        assertEquals(0, two.queue.send(A))
        assertEquals("delete", server.received.last().second.text("op"))
        assertEquals(NOTHING.copy(removed = 1), one.pull())
        assertEquals(emptyList(), one.care.sameDayFor(plant1.id))
        assertEquals(due + 30, one.care.scheduleFor(plant1.id, CareType.FERTILIZING)?.nextDueEpochDay, "the schedule stays")
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun aPlantDeletionCarriesItsCareAndTakesItOffEveryDevice() = runBlocking {
        val (one, two) = twoDevices {
            care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due))
            care.saveSchedule(CareSchedule(it.id, CareType.REPOTTING, 365, due))
            assertIs<CareCloseResult.Closed>(care.complete(it.id, CareType.REPOTTING, due, "c-1", now, seoul))
        }
        val plant1 = one.plant()
        val known = listOf(
            "fertilizing_schedules" to plant1.id.toString(), "repotting_schedules" to plant1.id.toString(), "care_completions" to "c-1",
        ).associate { (table, local) -> table to (one.serverIdOf(table, local) to one.db.syncDao().row(table, local)?.serverVersion) }
        val writes = server.received.size
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant1.id))
        assertEquals(0, one.queue.send(A))

        val request = server.received.drop(writes).single().second
        assertEquals(listOf("plants", "delete"), listOf(request.text("table_name"), request.text("op")))
        val children = request.getValue("children").jsonObject
        for ((table, idAndVersion) in known) {
            assertEquals(idAndVersion.second.toString(), children.getValue(table).jsonObject.getValue(idAndVersion.first).jsonPrimitive.content, table)
        }
        assertEquals(emptyList(), listOf("plants", "fertilizing_schedules", "repotting_schedules", "care_completions").flatMap(::liveRows))
        assertEquals(0, one.queue.count(A))
        assertEquals(NOTHING.copy(removed = 1), two.pull())
        assertEquals(emptyList(), two.plants.getAll())
        assertEquals(emptyList(), two.care.schedules())
        assertEquals(one.picture(), two.picture())
    }

    @Test
    fun cancellingTheDeletionOfAPlantFertilizedElsewhereBringsItsCareBack() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plant1 = one.plant()
        val plantId = one.serverIdOf("plants", plant1.id.toString())
        one.client.reachable = false
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(plant1.id))
        assertIs<CareCloseResult.Closed>(two.care.complete(two.plant().id, CareType.FERTILIZING, due, "c-9", now, seoul))
        assertEquals(0, two.queue.send(A))
        one.client.reachable = true
        assertEquals(1, one.queue.send(A), "the deletion waits for the user")
        assertEquals(1, liveRows("care_completions").size, "nothing deleted without the user")

        val conflict = one.deletes.deletedPlants().single()
        assertEquals(DeleteConflictKind.DELETED_CHANGED_PLANT, conflict.kind)
        assertEquals(2, conflict.records, "the fertilizing schedule and the completion")
        val writes = server.received.size
        assertEquals(emptyList(), one.deletes.resolve(conflict, DeleteChoice.KEEP))
        assertEquals(0, one.queue.send(A))
        assertEquals(writes, server.received.size, "nothing is sent")
        val back = one.plant()
        assertEquals(plantId, one.serverIdOf("plants", back.id.toString()))
        assertEquals(CareSchedule(back.id, CareType.FERTILIZING, 30, due + 30), one.care.scheduleFor(back.id, CareType.FERTILIZING))
        assertEquals(1, one.care.historyFor(back.id).size)
        two.pull()
        assertEquals(one.picture(), two.picture())
    }

    // CF-3, found by QA on d61b180: device one deletes a plant that has only a fertilizing schedule; device
    // two's fertilizing change meets the deletion, then device two, offline, adds a repotting schedule and
    // picks 식물 되살리기. The plant must reach the server before anything under it, also when its own
    // write is refused and tried again, and then everything waiting goes with no second pick.
    @Test
    fun bringingThePlantBackSendsItBeforeCareSavedAroundThePickAlsoThroughARetry() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plantId = one.serverIdOf("plants", one.plant().id.toString())
        val plant2 = two.plant()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))

        two.care.saveSchedule(CareSchedule(plant2.id, CareType.FERTILIZING, 45, due))
        assertEquals(1, two.queue.send(A), "the change under the deleted plant waits for the user")
        two.client.reachable = false
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 365, due + 100))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT to 1, conflict.kind to conflict.records)
        assertEquals(emptyList(), two.deletes.resolve(conflict, DeleteChoice.KEEP))
        // Still offline after the pick: a fertilizing completion, saved after the plant's change.
        assertIs<CareCloseResult.Closed>(two.care.complete(plant2.id, CareType.FERTILIZING, due, "c-1", now, seoul))

        // Online again, the plant's write is refused for now: nothing under the plant goes before it,
        // neither in this round nor in one that comes before the plant's wait is over.
        val writes = server.received.size
        two.client.reachable = true
        server.failPlantWritesWith = 503
        assertEquals(4, two.queue.send(A))
        assertEquals(4, two.queue.send(A, early = false))
        assertEquals(emptyList(), server.received.drop(writes).map { it.second.text("table_name") })
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id))

        // The plant goes again and is back; the repotting schedule, the fertilizing change and the completion follow.
        server.failPlantWritesWith = null
        assertEquals(0, two.queue.send(A))
        assertEquals(
            listOf("plants", "repotting_schedules", "fertilizing_schedules", "care_completions"),
            server.received.drop(writes).map { it.second.text("table_name") },
        )
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id), "no second pick")
        assertEquals(listOf(plantId), liveRows("plants").map { it.text("id") })
        assertEquals(
            listOf("45", "365"),
            listOf("fertilizing_schedules", "repotting_schedules").map { liveRows(it).single().text("interval_days") },
        )
        assertEquals(1, liveRows("care_completions").size)
        one.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    // CF-3, found by QA on 85e1875: device two's repotting schedule reaches the server while the plant is
    // deleted there, and the server's refusal is lost on the way back. After 식물 되살리기 the resend gets that
    // refusal again (one answer per request_id). It is from before the plant came back and nothing was
    // written for it, so the schedule goes again as a new request, with no second pick.
    @Test
    fun aRefusalUnderTheDeletedPlantLostOnTheWayIsNotShownAgainAfterThePlantIsBack() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plantId = one.serverIdOf("plants", one.plant().id.toString())
        val plant2 = two.plant()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))

        two.care.saveSchedule(CareSchedule(plant2.id, CareType.FERTILIZING, 45, due))
        assertEquals(1, two.queue.send(A), "the change under the deleted plant waits for the user")
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 365, due + 100))
        val writes = server.received.size
        server.loseNextAnswer = true
        assertEquals(2, two.queue.send(A))
        val refused = server.received.drop(writes).single()
        assertEquals("repotting_schedules", refused.second.text("table_name"))
        assertEquals(emptyList(), liveRows("repotting_schedules"))

        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT to 1, conflict.kind to conflict.records)
        assertEquals(emptyList(), two.deletes.resolve(conflict, DeleteChoice.KEEP))
        assertEquals(0, two.queue.send(A))

        val sent = server.received.drop(writes + 1)
        assertEquals(
            listOf("plants", "repotting_schedules", "repotting_schedules", "fertilizing_schedules"),
            sent.map { it.second.text("table_name") },
        )
        assertEquals(refused, sent[1], "the resend repeats the refused request")
        assertTrue(sent[2].first != refused.first, "the schedule then goes as a new request")
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id), "no second pick")
        assertEquals(listOf(plantId), liveRows("plants").map { it.text("id") })
        assertEquals(
            listOf("45", "365"),
            listOf("fertilizing_schedules", "repotting_schedules").map { liveRows(it).single().text("interval_days") },
        )
        one.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    // The other side: a change the server wrote before the plant was deleted, whose answer was lost, goes
    // again after 식물 되살리기 with its own request_id and is not written twice.
    @Test
    fun aChangeWrittenBeforeThePlantWasDeletedWhoseAnswerWasLostIsNotWrittenTwice() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plant2 = two.plant()
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 365, due + 100))
        val writes = server.received.size
        server.loseNextAnswer = true
        assertEquals(1, two.queue.send(A))
        val written = server.received.drop(writes).single()
        assertEquals("365", liveRows("repotting_schedules").single().text("interval_days"))

        // Device one gets the schedule and deletes the plant with it.
        one.pull()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))
        assertEquals(emptyList(), liveRows("repotting_schedules"))

        // Device two's fertilizing change meets the deletion while the repotting write waits for its retry.
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.FERTILIZING, 45, due))
        assertEquals(2, two.queue.send(A, early = false))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(emptyList(), two.deletes.resolve(conflict, DeleteChoice.KEEP))
        assertEquals(0, two.queue.send(A))

        val repotting = server.received.drop(writes).filter { it.second.text("table_name") == "repotting_schedules" }
        assertEquals(listOf(written, written), repotting, "the same request again, answered as written")
        assertEquals(
            listOf("45", "365"),
            listOf("fertilizing_schedules", "repotting_schedules").map { liveRows(it).single().text("interval_days") },
        )
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id))
        two.pull()
        one.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    // A record the server deleted together with the plant, changed here offline while the plant's conflict
    // waits: after 식물 되살리기 it goes on the version this device knew, with no other conflict (the
    // deletion and the return changed none of its values).
    @Test
    fun aRecordChangedOfflineBeforeThePickGoesAfterThePlantWithNoConflict() = runBlocking {
        val (one, two) = twoDevices {
            care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due))
            care.saveSchedule(CareSchedule(it.id, CareType.REPOTTING, 365, due + 100))
        }
        val plant2 = two.plant()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))

        two.care.saveSchedule(CareSchedule(plant2.id, CareType.FERTILIZING, 45, due))
        assertEquals(1, two.queue.send(A), "the change under the deleted plant waits for the user")
        two.client.reachable = false
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 730, due + 100))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(emptyList(), two.deletes.resolve(conflict, DeleteChoice.KEEP))
        two.client.reachable = true
        assertEquals(0, two.queue.send(A))

        assertEquals(emptyList(), two.deletes.forPlant(plant2.id), "no second pick")
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id), "no conflict of a record")
        assertEquals(
            listOf("45", "730"),
            listOf("fertilizing_schedules", "repotting_schedules").map { liveRows(it).single().text("interval_days") },
        )
        one.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    private fun JsonObject.version() = text("server_version").toLong()

    /**
     * Device two's repotting write of 365 is written and its answer is lost. Device one gets it and
     * deletes the plant. Device two's fertilizing change (45) meets the deletion while the 365 waits
     * for its retry; device two changes the schedule to 730 and picks 식물 되살리기. Returns the
     * version the 365 was written at and its request (request_id, request).
     */
    private suspend fun aLostWriteChangedAgainAndThePlantBroughtBack(one: Device, two: Device): Pair<Long, Pair<String, JsonObject>> {
        val plant2 = two.plant()
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 365, due + 100))
        val writes = server.received.size
        server.loseNextAnswer = true
        assertEquals(1, two.queue.send(A))
        val written = server.received.drop(writes).single()
        val first = liveRows("repotting_schedules").single().version()
        one.pull()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))

        two.care.saveSchedule(CareSchedule(plant2.id, CareType.FERTILIZING, 45, due))
        assertEquals(2, two.queue.send(A, early = false))
        two.care.saveSchedule(CareSchedule(plant2.id, CareType.REPOTTING, 730, due + 100))
        val conflict = two.deletes.forPlant(plant2.id).single()
        assertEquals(emptyList(), two.deletes.resolve(conflict, DeleteChoice.KEEP))
        return first to written
    }

    // CF-3, found by QA on af642f1: after 식물 되살리기 the resend of the 365 gets its first answer again
    // (applied, at the version before the deletion), and nothing is written twice. The 730 then goes on
    // that version: the deletion and the return changed no value of the schedule, so it is no CF-1.
    @Test
    fun aScheduleChangedAgainAfterAWriteWhoseAnswerWasLostGoesAfterThePlantIsBack() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plant2 = two.plant()
        val writes = server.received.size
        val (first, written) = aLostWriteChangedAgainAndThePlantBroughtBack(one, two)
        assertEquals(0, two.queue.send(A))

        val repotting = server.received.drop(writes).filter { it.second.text("table_name") == "repotting_schedules" }
        assertEquals(listOf(written, written), repotting.take(2), "the same request again, answered as written")
        assertEquals(3, repotting.size)
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id), "no second pick")
        assertEquals(emptyList(), two.conflicts.forPlant(plant2.id), "no conflict of a record")
        val schedule = liveRows("repotting_schedules").single()
        assertEquals("730" to first + 3, schedule.text("interval_days") to schedule.version(), "deleted, brought back, changed")
        assertEquals("45", liveRows("fertilizing_schedules").single().text("interval_days"))
        one.pull()
        assertEquals(one.picture(), two.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A))
    }

    // The guard of the same flow: another device's change of the schedule after the plant is back, before the
    // 730 goes, is still an edit conflict (CF-1), shown to the user with the other device's value.
    @Test
    fun anotherDevicesChangeAfterThePlantIsBackStaysAnEditConflict() = runBlocking {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val plant2 = two.plant()
        val (first, _) = aLostWriteChangedAgainAndThePlantBroughtBack(one, two)
        // The plant and the fertilizing change go; the 365's resend waits for its retry, the 730 behind it.
        assertEquals(1, two.queue.send(A, early = false))
        one.pull()
        val plant1 = one.plant()
        assertEquals(365, one.care.scheduleFor(plant1.id, CareType.REPOTTING)?.intervalDays)
        one.care.saveSchedule(CareSchedule(plant1.id, CareType.REPOTTING, 500, due + 100))
        assertEquals(0, one.queue.send(A))

        assertEquals(1, two.queue.send(A))
        val conflict = two.conflicts.forPlant(plant2.id).single()
        assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 730, due + 100), conflict.mine)
        assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 500, due + 100), conflict.theirs)
        val schedule = liveRows("repotting_schedules").single()
        assertEquals("500" to first + 3, schedule.text("interval_days") to schedule.version())
        assertEquals(emptyList(), two.deletes.forPlant(plant2.id))
    }

    // Device two is asked about a plant device one deleted. Device three brings the plant back meanwhile.
    // 식물 삭제 유지 on two then drops two's waiting change and sends nothing, and the next pull gives two
    // the plant the server has, as three left it.
    @Test
    fun keepingADeletionAfterAnotherDeviceBroughtThePlantBackGetsThePlantOnTheNextPull() = runBlocking {
        val (one, two) = twoDevices {
            care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due))
            care.saveSchedule(CareSchedule(it.id, CareType.REPOTTING, 180, due + 100))
        }
        val three = Device(3)
        three.signIn(A)
        three.pull()
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))

        two.care.saveSchedule(CareSchedule(two.plant().id, CareType.REPOTTING, 365, due + 100))
        assertEquals(1, two.queue.send(A), "the change under the deleted plant waits for the user")
        three.care.saveSchedule(CareSchedule(three.plant().id, CareType.FERTILIZING, 45, due))
        three.queue.send(A)
        assertEquals(emptyList(), three.deletes.resolve(three.deletes.forPlant(three.plant().id).single(), DeleteChoice.KEEP))
        assertEquals(0, three.queue.send(A))

        two.pull()
        val shown = two.deletes.forPlant(two.plant().id).single()
        val writes = server.received.size
        assertEquals(emptyList(), two.deletes.resolve(shown, DeleteChoice.DELETE))
        assertEquals(emptyList(), two.plants.getAll())
        assertEquals(0, two.queue.send(A))
        assertEquals(writes, server.received.size, "nothing sent")

        two.pull()
        one.pull()
        assertEquals(three.picture(), two.picture())
        assertEquals(three.picture(), one.picture())
        assertEquals(
            listOf("45", "180"),
            listOf("fertilizing_schedules", "repotting_schedules").map { liveRows(it).single().text("interval_days") },
        )
        assertEquals(0, one.queue.count(A) + two.queue.count(A) + three.queue.count(A))
    }

    // The plant row itself, like the records under it: device two renames the plant offline, device one
    // deletes it and device three brings it back unchanged. Two's rename was made on a version at which
    // the plant had the values it has now, so it goes with no question when two sends it after the return.
    @Test
    fun aPlantRenamedOfflineGoesAfterAnotherDeviceBroughtThePlantBack() = runBlocking {
        aRenameMeetsAPlantAnotherDeviceBroughtBack(refusedFirst = false)
    }

    // The same rename sent while the plant was deleted is refused and waits for the user. After the other
    // device's return, 식물 되살리기 on two sends it with no further question.
    @Test
    fun aPlantRenameRefusedUnderTheDeletionGoesWhenPickedAfterAnotherDeviceBroughtThePlantBack() = runBlocking {
        aRenameMeetsAPlantAnotherDeviceBroughtBack(refusedFirst = true)
    }

    private suspend fun aRenameMeetsAPlantAnotherDeviceBroughtBack(refusedFirst: Boolean) {
        val (one, two) = twoDevices { care.saveSchedule(CareSchedule(it.id, CareType.FERTILIZING, 30, due)) }
        val three = Device(3)
        three.signIn(A)
        three.pull()
        two.plants.update(two.plant().copy(name = "큰 화분"))
        assertIs<PlantDeleteResult.Deleted>(one.plants.delete(one.plant().id))
        assertEquals(0, one.queue.send(A))
        if (refusedFirst) assertEquals(1, two.queue.send(A), "the rename of the deleted plant waits for the user")

        three.care.saveSchedule(CareSchedule(three.plant().id, CareType.FERTILIZING, 45, due))
        three.queue.send(A)
        assertEquals(emptyList(), three.deletes.resolve(three.deletes.forPlant(three.plant().id).single(), DeleteChoice.KEEP))
        assertEquals(0, three.queue.send(A))

        two.pull()
        if (refusedFirst) {
            assertEquals(emptyList(), two.deletes.resolve(two.deletes.forPlant(two.plant().id).single(), DeleteChoice.KEEP))
        }
        assertEquals(0, two.queue.send(A))
        assertEquals(emptyList(), two.conflicts.forPlant(two.plant().id), "no edit conflict")
        assertEquals(emptyList(), two.deletes.forPlant(two.plant().id))
        assertEquals("큰 화분", liveRows("plants").single().text("name"))
        two.pull()
        one.pull()
        three.pull()
        assertEquals(two.picture(), one.picture())
        assertEquals(two.picture(), three.picture())
        assertEquals(0, one.queue.count(A) + two.queue.count(A) + three.queue.count(A))
    }
}
