package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.Season
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.SuggestionBasis
import app.leafdam.schedule.cycleSuggestions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val ACCOUNT = "11111111-1111-1111-1111-111111111111"

private val NOTHING_PULLED = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

private val SCHEDULE_TABLES = listOf("watering_schedules", "fertilizing_schedules", "repotting_schedules")

/**
 * Approving a cycle suggestion (docs/care-suggestions.md) between two devices of one account, each
 * with its own Room file on one server with the rules of sync_write ([FakeSyncServer]): a rejected
 * suggestion changes nothing anywhere, an approved one is one queued change that reaches the other
 * device, one computed from a schedule that changed since is not applied.
 */
class CycleSuggestionSyncTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..2).map { context.getDatabasePath("cycle-suggest-sync-test-$it.db") }

    /** 2027-01-12, a winter day: today, and the day every schedule of the setup is counted from. */
    private val today = LocalDate.parse("2027-01-12").toEpochDays()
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
        val plants = PlantRepository(db)
        val watering = WateringScheduleRepository(db)
        val events = WateringRepository(db)
        val care = CareRepository(db)

        suspend fun signIn(userId: String) {
            client.session = userId
            AccountPartitions(db).signedIn(userId)
        }

        suspend fun pull(): PullResult = checkNotNull(queue.pull(ACCOUNT)) { "the server was not read" }

        suspend fun plant(): Plant = plants.getAll().single()

        suspend fun serverIdOf(table: String, localId: String): String = checkNotNull(db.syncDao().row(table, localId)).serverId

        /** What this device keeps of the schedules, by the plant's server id so two devices compare. */
        suspend fun picture(): List<String> = buildList {
            for (plant in plants.getAll()) {
                val plantId = serverIdOf("plants", plant.id.toString())
                watering.scheduleFor(plant.id)?.let { add("watering of $plantId: ${it.intervalDays} ${it.nextDueEpochDay}") }
                care.schedules().filter { it.plantId == plant.id }.forEach {
                    add("${it.type} of $plantId: ${it.intervalDays} ${it.nextDueEpochDay}")
                }
            }
        }.sorted()

        /** The suggestions for the plant on this device from its repositories, as the suggestion screen asks for them. */
        suspend fun suggestions(soil: SoilState): List<CycleSuggestion> {
            val plant = plant()
            return cycleSuggestions(
                today, soil, watering.scheduleFor(plant.id), events.historyFor(plant.id),
                care.schedules().filter { it.plantId == plant.id }, care.historyFor(plant.id),
            )
        }

        /** The three suggestions of [setUp]'s schedules: wet soil gives watering's and fertilizing's, compacted soil repotting's. */
        suspend fun threeSuggestions(): List<CycleSuggestion> {
            val wet = suggestions(SoilState.WET)
            val compacted = suggestions(SoilState.COMPACTED)
            return listOf(
                wet.single { it.kind == ScheduleKind.WATERING },
                wet.single { it.kind == ScheduleKind.FERTILIZING },
                compacted.single { it.kind == ScheduleKind.REPOTTING },
            )
        }

        /** The changes of the plant that wait in the queue: (table, state). */
        suspend fun queued(): List<Pair<String, String>> = db.syncDao().itemsUnder(plant().id).map { it.table to it.state }.sortedBy { it.first }
    }

    /**
     * Device one makes a plant with watering every 7 days (next today), fertilizing every 30 (in 5 days)
     * and repotting every 12 (tomorrow), sends, and device two, empty, signs in and pulls it.
     */
    private suspend fun twoDevices(): Pair<Device, Device> {
        val one = Device(1)
        one.signIn(ACCOUNT)
        val plant = one.plants.add("몬스테라", "거실")
        one.watering.save(WateringSchedule(plant.id, 7, today))
        one.care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, today + 5))
        one.care.saveSchedule(CareSchedule(plant.id, CareType.REPOTTING, 12, today + 1))
        assertEquals(0, one.queue.send(ACCOUNT))
        val two = Device(2)
        two.signIn(ACCOUNT)
        assertEquals(NOTHING_PULLED.copy(written = 4), two.pull())
        assertEquals(one.picture(), two.picture())
        return one to two
    }

    private fun liveRows(table: String): List<JsonObject> = server.rowsOf(table).filter { it["deleted_at"] is JsonNull }

    /** The server's schedule rows: table, interval, next due, server_version. */
    private fun serverSchedules(): List<String> = SCHEDULE_TABLES.flatMap { table ->
        liveRows(table).map { row ->
            "$table ${row.getValue("interval_days").jsonPrimitive.content} ${row.getValue("next_due_on").jsonPrimitive.content} " +
                "v${row.getValue("server_version").jsonPrimitive.content}"
        }
    }

    private val atStart = listOf("watering_schedules 7 2027-01-12 v1", "fertilizing_schedules 30 2027-01-17 v1", "repotting_schedules 12 2027-01-13 v1")

    private val expectedSuggestions = listOf(
        CycleSuggestion(ScheduleKind.WATERING, SuggestionBasis.SoilStillWet(Season.WINTER), 7, today, 10, today + 3),
        CycleSuggestion(ScheduleKind.FERTILIZING, SuggestionBasis.WinterFertilizing, 30, today + 5, 60, today + 35),
        CycleSuggestion(ScheduleKind.REPOTTING, SuggestionBasis.CompactedSoil, 12, today + 1, 9, today),
    )

    @Test
    fun aRejectedSuggestionLeavesSchedulesQueueAndServerAsTheyWere() = runBlocking {
        val (one, two) = twoDevices()
        assertEquals(atStart, serverSchedules())

        // The user looks at all three and rejects each: the screen calls nothing.
        assertEquals(expectedSuggestions, one.threeSuggestions())
        assertEquals(expectedSuggestions, two.threeSuggestions(), "the other device computes the same")

        val expectedPicture = listOf(
            "FERTILIZING of ${one.serverIdOf("plants", one.plant().id.toString())}: 30 ${today + 5}",
            "REPOTTING of ${one.serverIdOf("plants", one.plant().id.toString())}: 12 ${today + 1}",
            "watering of ${one.serverIdOf("plants", one.plant().id.toString())}: 7 $today",
        ).sorted()
        val writes = server.received.size
        for (device in listOf(one, two)) {
            assertEquals(expectedPicture, device.picture())
            assertEquals(emptyList(), device.queued(), "no waiting change")
            assertEquals(0, device.queue.count(ACCOUNT))
        }
        assertEquals(0, one.queue.send(ACCOUNT))
        assertEquals(0, two.queue.send(ACCOUNT))
        assertEquals(NOTHING_PULLED, one.pull())
        assertEquals(NOTHING_PULLED, two.pull())
        assertEquals(writes, server.received.size, "nothing was sent")
        assertEquals(atStart, serverSchedules())
    }

    @Test
    fun anApprovedSuggestionOfEachKindIsOneChangeThatReachesTheOtherDevice() = runBlocking {
        val (one, two) = twoDevices()
        val suggestions = one.threeSuggestions()
        assertEquals(expectedSuggestions, suggestions)
        val plantId = one.plant().id

        for (suggestion in suggestions) {
            assertTrue(approveSuggestion(plantId, suggestion, one.watering, one.care), suggestion.kind.name)
        }
        assertEquals(WateringSchedule(plantId, 10, today + 3), one.watering.scheduleFor(plantId))
        assertEquals(CareSchedule(plantId, CareType.FERTILIZING, 60, today + 35), one.care.scheduleFor(plantId, CareType.FERTILIZING))
        assertEquals(CareSchedule(plantId, CareType.REPOTTING, 9, today), one.care.scheduleFor(plantId, CareType.REPOTTING))
        assertEquals(
            listOf("fertilizing_schedules" to "waiting", "repotting_schedules" to "waiting", "watering_schedules" to "waiting"),
            one.queued(),
            "one change per approval",
        )
        assertEquals(3, one.queue.count(ACCOUNT))
        assertEquals(atStart, serverSchedules(), "nothing reaches the server before the change goes out")

        assertEquals(0, one.queue.send(ACCOUNT))
        assertEquals(emptyList(), one.queued())
        assertEquals(
            listOf("watering_schedules 10 2027-01-15 v2", "fertilizing_schedules 60 2027-02-16 v2", "repotting_schedules 9 2027-01-12 v2"),
            serverSchedules(),
        )

        assertEquals(NOTHING_PULLED.copy(written = 3), two.pull())
        val plant2 = two.plant().id
        assertEquals(WateringSchedule(plant2, 10, today + 3), two.watering.scheduleFor(plant2))
        assertEquals(CareSchedule(plant2, CareType.FERTILIZING, 60, today + 35), two.care.scheduleFor(plant2, CareType.FERTILIZING))
        assertEquals(CareSchedule(plant2, CareType.REPOTTING, 9, today), two.care.scheduleFor(plant2, CareType.REPOTTING))
        assertEquals(one.picture(), two.picture())

        // What was approved is settled: with the soil moist nothing is left to suggest.
        assertEquals(emptyList(), one.suggestions(SoilState.MOIST))
        assertEquals(0, one.queue.count(ACCOUNT) + two.queue.count(ACCOUNT))
    }

    @Test
    fun aSuggestionComputedBeforeAnotherDeviceChangedTheScheduleIsNotApplied() = runBlocking {
        val (one, two) = twoDevices()
        val suggestions = one.threeSuggestions()
        val plantId = one.plant().id
        val plant2 = two.plant().id

        // Device two changes all three schedules and sends them; device one receives them.
        two.watering.save(WateringSchedule(plant2, 5, today + 2))
        two.care.saveSchedule(CareSchedule(plant2, CareType.FERTILIZING, 45, today + 5))
        two.care.saveSchedule(CareSchedule(plant2, CareType.REPOTTING, 6, today + 4))
        assertEquals(0, two.queue.send(ACCOUNT))
        assertEquals(NOTHING_PULLED.copy(written = 3), one.pull())
        val pulled = one.picture()
        assertEquals(two.picture(), pulled)
        val writes = server.received.size

        for (suggestion in suggestions) {
            assertFalse(approveSuggestion(plantId, suggestion, one.watering, one.care), suggestion.kind.name)
        }
        assertEquals(WateringSchedule(plantId, 5, today + 2), one.watering.scheduleFor(plantId))
        assertEquals(CareSchedule(plantId, CareType.FERTILIZING, 45, today + 5), one.care.scheduleFor(plantId, CareType.FERTILIZING))
        assertEquals(CareSchedule(plantId, CareType.REPOTTING, 6, today + 4), one.care.scheduleFor(plantId, CareType.REPOTTING))
        assertEquals(pulled, one.picture())
        assertEquals(emptyList(), one.queued(), "no change queued")
        assertEquals(0, one.queue.send(ACCOUNT))
        assertEquals(writes, server.received.size, "nothing was sent")
        assertEquals(
            listOf("watering_schedules 5 2027-01-14 v2", "fertilizing_schedules 45 2027-01-17 v2", "repotting_schedules 6 2027-01-16 v2"),
            serverSchedules(),
        )
    }

    @Test
    fun aSuggestionIsNotAppliedToAScheduleThatIsNotThere() = runBlocking {
        val one = Device(1)
        one.signIn(ACCOUNT)
        val plant = one.plants.add("몬스테라", "거실")
        one.care.saveSchedule(CareSchedule(plant.id, CareType.FERTILIZING, 30, today))
        assertEquals(0, one.queue.send(ACCOUNT))
        val writes = server.received.size

        // No watering schedule and no repotting schedule.
        assertFalse(one.watering.replace(WateringSchedule(plant.id, 7, today), WateringSchedule(plant.id, 10, today + 3)))
        assertFalse(one.care.replaceSchedule(CareSchedule(plant.id, CareType.REPOTTING, 12, today), CareSchedule(plant.id, CareType.REPOTTING, 9, today)))
        assertFalse(approveSuggestion(plant.id, expectedSuggestions[0], one.watering, one.care))
        assertFalse(approveSuggestion(plant.id, expectedSuggestions[2].copy(fromNextDueEpochDay = today), one.watering, one.care))
        assertNull(one.watering.scheduleFor(plant.id))
        assertNull(one.care.scheduleFor(plant.id, CareType.REPOTTING))
        // The fertilizing schedule is another type's and stays; a plant that is not there has no schedule either.
        assertEquals(CareSchedule(plant.id, CareType.FERTILIZING, 30, today), one.care.scheduleFor(plant.id, CareType.FERTILIZING))
        assertFalse(one.watering.replace(WateringSchedule(404, 7, today), WateringSchedule(404, 10, today)))
        assertFalse(one.care.replaceSchedule(CareSchedule(404, CareType.FERTILIZING, 30, today), CareSchedule(404, CareType.FERTILIZING, 60, today)))

        assertEquals(emptyList(), one.queued())
        assertEquals(0, one.queue.send(ACCOUNT))
        assertEquals(writes, server.received.size)
        assertEquals(listOf("fertilizing_schedules 30 2027-01-12 v1"), serverSchedules())
    }

    @Test
    fun aMatchingScheduleIsReplacedThroughTheSameChecksAsSave() = runBlocking {
        val (one, _) = twoDevices()
        val plantId = one.plant().id
        // A value the server would refuse is refused here, nothing changes.
        val before = CareSchedule(plantId, CareType.FERTILIZING, 30, today + 5)
        assertFailsWith<IllegalArgumentException> { one.care.replaceSchedule(before, before.copy(intervalDays = 366)) }
        assertEquals(before, one.care.scheduleFor(plantId, CareType.FERTILIZING))
        assertEquals(emptyList(), one.queued())
        // The watering one: the old values must match exactly, the interval as well as the due date.
        assertFalse(one.watering.replace(WateringSchedule(plantId, 7, today + 1), WateringSchedule(plantId, 10, today + 4)))
        assertFalse(one.watering.replace(WateringSchedule(plantId, 8, today), WateringSchedule(plantId, 10, today + 3)))
        assertTrue(one.watering.replace(WateringSchedule(plantId, 7, today), WateringSchedule(plantId, 10, today + 3)))
        assertEquals(WateringSchedule(plantId, 10, today + 3), one.watering.scheduleFor(plantId))
        assertEquals(listOf("watering_schedules" to "waiting"), one.queued())
    }
}
