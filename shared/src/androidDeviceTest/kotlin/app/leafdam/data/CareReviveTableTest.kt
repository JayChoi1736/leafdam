package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val ACCOUNT = "11111111-1111-1111-1111-111111111111"

/** When device Y changes the repotting schedule (to 365): before its 식물 되살리기, or after the plant is back. */
internal enum class ReviveEdit { BEFORE_REVIVE, AFTER_REVIVE }

/** What became of Y's request for that change. */
internal enum class ReviveDelivery {
    /** Saved while offline after the plant's conflict came; never tried before the pick (before the revive only). */
    UNSENT,

    /** Tried, and failed before it reached the server: the request is kept and goes again. */
    DROPPED,

    /** Reached the server and the answer came back. Before the revive it reached the deleted plant and was refused. */
    ANSWERED,

    /** Reached the server, which kept its answer, and the answer was lost. Before the revive: a refusal under the deleted plant. */
    LOST,

    /** Reached the server before the plant was deleted and was written; the answer was lost (before the revive only). */
    WRITTEN_LOST,
}

/** Whether another device changed the repotting schedule (to 500): no, before deleting the plant, or once the plant is back. */
internal enum class ReviveOther { NONE, BEFORE_DELETE, AFTER_REVIVE }

/** Who picks 식물 되살리기: device Y, or a third device R while Y is away with its change. */
internal enum class Reviver { Y, OTHER }

/**
 * One case of a care schedule change around 식물 되살리기 (CF-3, docs/sync-conflicts.md). Device Z
 * deletes a plant with a fertilizing (30) and, when [existing], a repotting (180) schedule; a
 * fertilizing change (45) of the [reviver] meets the deletion and that device picks 식물 되살리기.
 * Y's repotting change (365, then [againTo]) goes as [edit] and [delivery] say, and another device
 * changes the schedule to 500 as [other] says. With [plantFailsOnce] the plant's write first gets a
 * 503. When R brings the plant back, Y reads the server and then sends; a refusal Y was already
 * shown ([ReviveDelivery.ANSWERED]) still takes Y's own pick. [qa] names the QA finding the row repeats.
 */
internal data class ReviveCase(
    val edit: ReviveEdit,
    val delivery: ReviveDelivery,
    val other: ReviveOther,
    val existing: Boolean = true,
    val againTo: Int? = null,
    val plantFailsOnce: Boolean = false,
    val reviver: Reviver = Reviver.Y,
    val qa: String = "",
) {
    /** Y's last value of the schedule. */
    val mine: Int get() = againTo ?: 365

    /** Y's change was written before the other device's 500 and nothing of Y's waits after it: the 500 is simply newer. */
    val othersIsNewer: Boolean get() = other != ReviveOther.NONE && delivery == ReviveDelivery.WRITTEN_LOST && againTo == null

    /** Another device changed the schedule while Y's change had not reached the server: Y is asked (CF-1). */
    val asked: Boolean get() = other != ReviveOther.NONE && !othersIsNewer

    /** The value every device and the server end with; Y picks its own value when asked. */
    val final: Int get() = if (othersIsNewer) 500 else mine

    /**
     * Writes of an existing schedule after 180: the deletion and the return, Y's write (or Y's pick
     * when asked), the other device's, and Y's change again. A change written twice or a lost
     * version shows here.
     */
    val writes: Int get() = 3 + (if (other != ReviveOther.NONE) 1 else 0) + (if (againTo != null) 1 else 0)

    override fun toString() = buildString {
        append("edit ").append(edit).append(" · ").append(delivery).append(" · other ").append(other)
        if (!existing) append(" · new schedule")
        againTo?.let { append(" · again to ").append(it) }
        if (plantFailsOnce) append(" · plant 503 once")
        if (reviver == Reviver.OTHER) append(" · brought back by another device")
        if (qa.isNotEmpty()) append(" (").append(qa).append(")")
    }
}

/**
 * Every combination of where Y's change stands when the plant comes back, against another
 * device's change, with Y or another device bringing the plant back, and the cases QA found
 * (R1 d61b180, R2 85e1875, R3 af642f1, R4 ccde539, R5 43081c3).
 */
internal val REVIVE_CASES: List<ReviveCase> = buildList {
    for (other in ReviveOther.entries) {
        for (delivery in ReviveDelivery.entries) {
            val qa = when {
                other == ReviveOther.NONE && delivery == ReviveDelivery.UNSENT -> "QA R2 85e1875: existing schedule changed offline while the conflict waits"
                other == ReviveOther.NONE && delivery == ReviveDelivery.DROPPED -> "QA R4 ccde539"
                other == ReviveOther.AFTER_REVIVE && delivery == ReviveDelivery.DROPPED -> "QA R4 guard: another device's change stays CF-1"
                other == ReviveOther.NONE && delivery == ReviveDelivery.WRITTEN_LOST -> "QA R2 85e1875 guard: written once"
                else -> ""
            }
            add(ReviveCase(ReviveEdit.BEFORE_REVIVE, delivery, other, qa = qa))
        }
        for (delivery in listOf(ReviveDelivery.DROPPED, ReviveDelivery.ANSWERED, ReviveDelivery.LOST)) {
            add(ReviveCase(ReviveEdit.AFTER_REVIVE, delivery, other))
        }
    }
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.WRITTEN_LOST, ReviveOther.NONE, againTo = 730, qa = "QA R3 af642f1"))
    add(
        ReviveCase(
            ReviveEdit.BEFORE_REVIVE, ReviveDelivery.WRITTEN_LOST, ReviveOther.AFTER_REVIVE, againTo = 730,
            qa = "QA R3 guard: another device's change stays CF-1",
        ),
    )
    add(
        ReviveCase(
            ReviveEdit.BEFORE_REVIVE, ReviveDelivery.UNSENT, ReviveOther.NONE, existing = false, plantFailsOnce = true,
            qa = "QA R1 d61b180: nothing under the plant before it, also through a retry",
        ),
    )
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.DROPPED, ReviveOther.NONE, existing = false))
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.ANSWERED, ReviveOther.NONE, existing = false))
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.LOST, ReviveOther.NONE, existing = false, qa = "QA R2 85e1875: refusal lost"))
    for (other in ReviveOther.entries) {
        for (delivery in ReviveDelivery.entries) {
            val qa = when {
                other == ReviveOther.NONE && delivery == ReviveDelivery.UNSENT -> "QA R5 43081c3: no other device changed the schedule"
                other != ReviveOther.NONE && delivery == ReviveDelivery.UNSENT -> "QA R5 guard: another device's change stays CF-1"
                else -> ""
            }
            add(ReviveCase(ReviveEdit.BEFORE_REVIVE, delivery, other, reviver = Reviver.OTHER, qa = qa))
        }
    }
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.WRITTEN_LOST, ReviveOther.NONE, againTo = 730, reviver = Reviver.OTHER))
    add(ReviveCase(ReviveEdit.BEFORE_REVIVE, ReviveDelivery.UNSENT, ReviveOther.NONE, existing = false, reviver = Reviver.OTHER))
}

/**
 * [REVIVE_CASES] on two or three devices of one account and a server with sync_write's rules
 * ([FakeSyncServer]). Each case ends with the server and every device holding the same plant,
 * fertilizing 45 and repotting [ReviveCase.final] at the version [ReviveCase.writes] gives, after
 * exactly the questions the case should ask (none, or one edit conflict), and nothing waiting.
 */
class CareReviveTableTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = (1..3).map { context.getDatabasePath("care-revive-table-$it.db") }
    private val due = LocalDate.parse("2027-01-12").toEpochDays()
    private val now = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()
    private val opened = mutableListOf<LeafdamDatabase>()

    @BeforeTest
    @AfterTest
    fun deleteDatabases() {
        opened.forEach { it.close() }
        opened.clear()
        files.forEach { context.deleteDatabase(it.absolutePath) }
    }

    private inner class Device(server: FakeSyncServer, number: Int) {
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, files[number - 1].absolutePath)
            .buildLeafdamDatabase().also { opened += it }
        val client = server.client(null)
        val queue = ChangeQueue(db, client, MemoryPhotoFiles()) { now }
        val conflicts = SyncConflicts(db)
        val deletes = DeleteConflicts(db)
        val plants = PlantRepository(db)
        val care = CareRepository(db)

        suspend fun signIn() {
            client.session = ACCOUNT
            AccountPartitions(db).signedIn(ACCOUNT)
        }

        suspend fun pull() {
            checkNotNull(queue.pull(ACCOUNT)) { "the server was not read" }
        }

        suspend fun plant(): Plant = plants.getAll().single()

        suspend fun repotting(value: Int) {
            care.saveSchedule(CareSchedule(plant().id, CareType.REPOTTING, value, due + 100))
        }

        /** What this device shows of the plant and its care. */
        suspend fun picture(): List<String> = buildList {
            val plant = plant()
            add("plant ${plant.name}")
            care.schedules().filter { it.plantId == plant.id }.forEach { add("${it.type} ${it.intervalDays} ${it.nextDueEpochDay}") }
        }.sorted()
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun FakeSyncServer.live(table: String): List<JsonObject> = rowsOf(table).filter { it["deleted_at"] is JsonNull }

    @Test
    fun everyWayAScheduleChangeCanStandWhenThePlantComesBackEndsTheSameEverywhere() {
        val failures = REVIVE_CASES.mapNotNull { case ->
            deleteDatabases()
            try {
                runBlocking { run(case) }
                println("revive case PASS: $case")
                null
            } catch (e: Throwable) {
                println("revive case FAIL: $case: $e")
                "$case: $e"
            }
        }
        assertEquals(47, REVIVE_CASES.size)
        assertEquals(emptyList(), failures, "${failures.size} of ${REVIVE_CASES.size} cases failed")
    }

    private suspend fun run(case: ReviveCase) {
        val server = FakeSyncServer(session = null)
        val z = Device(server, 1)
        val y = Device(server, 2)
        z.signIn()
        val plantZ = z.plants.add("몬스테라", "거실")
        z.care.saveSchedule(CareSchedule(plantZ.id, CareType.FERTILIZING, 30, due))
        if (case.existing) z.care.saveSchedule(CareSchedule(plantZ.id, CareType.REPOTTING, 180, due + 100))
        assertEquals(0, z.queue.send(ACCOUNT))
        y.signIn()
        y.pull()
        val r = if (case.reviver == Reviver.OTHER) Device(server, 3) else null
        r?.signIn()
        r?.pull()
        val plantY = y.plant().id
        val scheduleId = checkNotNull(z.db.syncDao().row("plants", plantZ.id.toString())).serverId // a schedule shares its plant's id
        val start = if (case.existing) server.live("repotting_schedules").single().text("server_version").toLong() else 0L
        val before = case.edit == ReviveEdit.BEFORE_REVIVE

        // Y's change before the plant is deleted on the server.
        if (before && case.delivery == ReviveDelivery.DROPPED) {
            y.repotting(365)
            y.client.reachable = false
            assertEquals(1, y.queue.send(ACCOUNT))
            y.client.reachable = true
        }
        if (before && case.delivery == ReviveDelivery.WRITTEN_LOST) {
            y.repotting(365)
            server.loseNextAnswer = true
            assertEquals(1, y.queue.send(ACCOUNT))
            assertEquals("365", server.live("repotting_schedules").single().text("interval_days"))
        }

        // Z changes the schedule (or not) and deletes the plant, knowing everything the server has.
        z.pull()
        if (case.other == ReviveOther.BEFORE_DELETE) {
            z.care.saveSchedule(CareSchedule(plantZ.id, CareType.REPOTTING, 500, due + 100))
            assertEquals(0, z.queue.send(ACCOUNT))
        }
        assertIs<PlantDeleteResult.Deleted>(z.plants.delete(plantZ.id))
        assertEquals(0, z.queue.send(ACCOUNT))

        // Y's change after the deletion, then Y's fertilizing change meets it; a change waiting for its retry stays.
        if (before && case.delivery == ReviveDelivery.ANSWERED) {
            y.repotting(365)
            assertEquals(1, y.queue.send(ACCOUNT, early = false))
        }
        if (before && case.delivery == ReviveDelivery.LOST) {
            y.repotting(365)
            server.loseNextAnswer = true
            assertEquals(1, y.queue.send(ACCOUNT, early = false))
        }
        if (r == null) {
            y.care.saveSchedule(CareSchedule(plantY, CareType.FERTILIZING, 45, due))
            y.queue.send(ACCOUNT, early = false)
        }
        if (before && case.delivery == ReviveDelivery.UNSENT) y.repotting(365)
        case.againTo?.let { y.repotting(it) }

        if (r == null) {
            val conflict = y.deletes.forPlant(plantY).single()
            assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
            assertEquals(emptyList(), y.deletes.resolve(conflict, DeleteChoice.KEEP))
            if (case.other == ReviveOther.AFTER_REVIVE) {
                server.afterNextPlantWrite = { server.changeElsewhere("repotting_schedules", scheduleId, "interval_days", 500) }
            }
            if (case.plantFailsOnce) {
                val writes = server.received.size
                server.failPlantWritesWith = 503
                y.queue.send(ACCOUNT)
                y.queue.send(ACCOUNT, early = false)
                assertEquals(emptyList(), server.received.drop(writes).map { it.second.text("table_name") }, "nothing under the plant before it")
                server.failPlantWritesWith = null
            }
            y.queue.send(ACCOUNT)
        } else {
            // R's fertilizing change meets the deletion and R brings the plant back; Y is away meanwhile.
            r.care.saveSchedule(CareSchedule(r.plant().id, CareType.FERTILIZING, 45, due))
            r.queue.send(ACCOUNT)
            val conflict = r.deletes.forPlant(r.plant().id).single()
            assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
            assertEquals(emptyList(), r.deletes.resolve(conflict, DeleteChoice.KEEP))
            assertEquals(0, r.queue.send(ACCOUNT))
            if (case.existing) {
                val back = server.live("repotting_schedules").single()
                assertEquals(if (case.other == ReviveOther.BEFORE_DELETE) "500" else if (case.delivery == ReviveDelivery.WRITTEN_LOST) "365" else "180", back.text("interval_days"))
            }
            if (case.other == ReviveOther.AFTER_REVIVE) {
                z.pull()
                z.care.saveSchedule(CareSchedule(z.plant().id, CareType.REPOTTING, 500, due + 100))
                assertEquals(0, z.queue.send(ACCOUNT))
            }
            // Y is back: it reads the server, then sends. A refusal it was shown before takes its own pick.
            y.pull()
            if (case.delivery == ReviveDelivery.ANSWERED) {
                val shown = y.deletes.forPlant(plantY).single()
                assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, shown.kind)
                assertEquals(emptyList(), y.deletes.resolve(shown, DeleteChoice.KEEP))
            }
            y.queue.send(ACCOUNT)
        }
        assertEquals(emptyList(), y.deletes.forPlant(plantY), "no second pick")

        // Y's change after the plant is back.
        if (!before) {
            y.repotting(365)
            when (case.delivery) {
                ReviveDelivery.DROPPED -> {
                    y.client.reachable = false
                    assertEquals(1, y.queue.send(ACCOUNT))
                    y.client.reachable = true
                }
                ReviveDelivery.LOST -> {
                    server.loseNextAnswer = true
                    assertEquals(1, y.queue.send(ACCOUNT))
                }
                else -> Unit
            }
            y.queue.send(ACCOUNT)
        }

        if (case.asked) {
            val asked = y.conflicts.forPlant(plantY).single()
            assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, case.mine, due + 100), asked.mine)
            assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 500, due + 100), asked.theirs)
            assertEquals("500", server.live("repotting_schedules").single().text("interval_days"), "nothing written before the pick")
            assertTrue(y.conflicts.resolve(asked, ConflictChoice.MINE))
            y.queue.send(ACCOUNT)
        }
        assertEquals(emptyList(), y.conflicts.forPlant(plantY), "no edit conflict left")
        assertEquals(emptyList(), y.deletes.forPlant(plantY), "no deletion conflict left")
        assertEquals(0, y.queue.count(ACCOUNT), "nothing waits on Y")

        val schedule = server.live("repotting_schedules").single()
        assertEquals(case.final.toString(), schedule.text("interval_days"), "the server's repotting")
        val version = schedule.text("server_version").toLong()
        assertEquals(if (case.existing) start + case.writes else 1L, version, "the server's repotting version")
        assertEquals("45", server.live("fertilizing_schedules").single().text("interval_days"))
        assertEquals(1, server.live("plants").size)

        y.pull()
        z.pull()
        assertEquals(case.final, z.care.scheduleFor(z.plant().id, CareType.REPOTTING)?.intervalDays, "Z's repotting")
        assertEquals(case.final, y.care.scheduleFor(plantY, CareType.REPOTTING)?.intervalDays, "Y's repotting")
        assertEquals(z.picture(), y.picture())
        assertEquals(version, y.db.syncDao().row("repotting_schedules", plantY.toString())?.serverVersion, "the version Y knows")
        assertEquals(0, y.queue.count(ACCOUNT) + z.queue.count(ACCOUNT), "nothing waits on either device")
        if (r != null) {
            r.pull()
            assertEquals(z.picture(), r.picture())
            assertEquals(0, r.queue.count(ACCOUNT), "nothing waits on R")
        }
    }
}
