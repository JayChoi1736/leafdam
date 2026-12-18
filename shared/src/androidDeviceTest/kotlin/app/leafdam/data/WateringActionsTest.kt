package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.schedule.recordedDateAt
import app.leafdam.schedule.todayTasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * Closing, canceling and correcting waterings against the real Room file
 * (docs/watering-actions.md). Dates follow docs/watering-date-timezone-rules.md with the user's
 * WD-1..WD-6 decisions: WD-3 action day + interval, WD-4 action day + 1, WD-5 keep the rhythm.
 */
class WateringActionsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("watering-actions-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val losAngeles = TimeZone.of("America/Los_Angeles")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun ms(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()

    /** 2027-01-12 08:00 in Seoul. */
    private val morning = ms("2027-01-11T23:00:00Z")

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    /** A plant watered every 3 days, due 2027-01-12. */
    private suspend fun plantDueOn12th(db: LeafdamDatabase, name: String = "몬스테라", interval: Int = 3): Plant {
        val plant = PlantRepository(db).add(name)
        WateringScheduleRepository(db).save(WateringSchedule(plant.id, interval, day("2027-01-12")))
        return plant
    }

    private suspend fun due(db: LeafdamDatabase, plantId: Long): Long =
        WateringScheduleRepository(db).scheduleFor(plantId)!!.nextDueEpochDay

    @Test
    fun eachKindStoresOneEventAndMovesTheScheduleByItsRule() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val a = plantDueOn12th(db, "완료할 식물")
        val b = plantDueOn12th(db, "미룰 식물")
        val c = plantDueOn12th(db, "건너뛸 식물")

        val done = watering.close(a.id, day("2027-01-12"), COMPLETED, "e-a", morning, seoul)
        val snoozed = watering.close(b.id, day("2027-01-12"), SNOOZED, "e-b", morning, seoul)
        val skipped = watering.close(c.id, day("2027-01-12"), SKIPPED, "e-c", morning, seoul)

        assertEquals(day("2027-01-15"), assertIs<CloseResult.Closed>(done).nextDueEpochDay)
        assertEquals(day("2027-01-13"), assertIs<CloseResult.Closed>(snoozed).nextDueEpochDay)
        assertEquals(day("2027-01-15"), assertIs<CloseResult.Closed>(skipped).nextDueEpochDay)
        assertEquals(listOf(day("2027-01-15"), day("2027-01-13"), day("2027-01-15")), listOf(a, b, c).map { due(db, it.id) })
        assertEquals(
            WateringEvent(
                "e-a", a.id, COMPLETED, morning, RecordedDate.Fixed(day("2027-01-12"), "Asia/Seoul"),
                closedDueEpochDay = day("2027-01-12"), dueAfterEpochDay = day("2027-01-15"),
            ),
            watering.historyFor(a.id).single(),
        )
        assertEquals(SNOOZED, watering.historyFor(b.id).single().kind)
        assertEquals(SKIPPED, watering.historyFor(c.id).single().kind)

        // Closed waterings leave today's list.
        val today = day("2027-01-12")
        assertEquals(emptyList(), todayTasks(PlantRepository(db).getAll(), WateringScheduleRepository(db).getAll(), today))
        db.close()
    }

    @Test
    fun doubleTapAndRetriesOfTheSameWateringKeepOneEvent() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val plant = plantDueOn12th(db)
        val dueDay = day("2027-01-12")

        val first = watering.close(plant.id, dueDay, COMPLETED, "tap-1", morning, seoul)
        // Second tap (new id), a different button on the same watering, and the same id retried.
        assertEquals(CloseResult.AlreadyClosed, watering.close(plant.id, dueDay, COMPLETED, "tap-2", morning + 50, seoul))
        assertEquals(CloseResult.AlreadyClosed, watering.close(plant.id, dueDay, SKIPPED, "tap-3", morning + 90, seoul))
        repeat(3) { assertEquals(first, watering.close(plant.id, dueDay, COMPLETED, "tap-1", morning + 1_000, seoul)) }

        assertEquals(listOf("tap-1"), watering.historyFor(plant.id).map { it.id })
        assertEquals(day("2027-01-15"), due(db, plant.id))
        db.close()
    }

    @Test
    fun concurrentTapsOnTheSameWateringStoreExactlyOneEvent() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val plant = plantDueOn12th(db)

        val results = (1..12).map { n ->
            async(Dispatchers.IO) {
                watering.close(plant.id, day("2027-01-12"), if (n % 2 == 0) COMPLETED else SNOOZED, "tap-$n", morning + n, seoul)
            }
        }.awaitAll()

        assertEquals(1, results.count { it is CloseResult.Closed })
        assertEquals(11, results.count { it == CloseResult.AlreadyClosed })
        val stored = watering.historyFor(plant.id).single()
        assertEquals((results.single { it is CloseResult.Closed } as CloseResult.Closed).event, stored)
        db.close()
    }

    @Test
    fun actionDayIsTakenAtTheTapAcrossSeoulMidnight() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val beforeMidnight = plantDueOn12th(db, "자정 전")
        val afterMidnight = plantDueOn12th(db, "자정 후")

        // 2027-01-12 23:59:59.999 and 2027-01-13 00:00:00.000 in Seoul. The list was built on the
        // 12th; the second tap lands after midnight and still closes the same watering, now overdue.
        watering.close(beforeMidnight.id, day("2027-01-12"), COMPLETED, "e1", ms("2027-01-12T14:59:59.999Z"), seoul)
        watering.close(afterMidnight.id, day("2027-01-12"), COMPLETED, "e2", ms("2027-01-12T15:00:00Z"), seoul)

        assertEquals(day("2027-01-15"), due(db, beforeMidnight.id))
        assertEquals(day("2027-01-16"), due(db, afterMidnight.id))
        assertEquals(RecordedDate.Fixed(day("2027-01-12"), "Asia/Seoul"), watering.historyFor(beforeMidnight.id).single().recordedDate)
        assertEquals(RecordedDate.Fixed(day("2027-01-13"), "Asia/Seoul"), watering.historyFor(afterMidnight.id).single().recordedDate)
        db.close()
    }

    @Test
    fun wrongInputChangesNothing() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val plant = plantDueOn12th(db)
        val noSchedule = PlantRepository(db).add("일정 없음")

        // Same instant is still 2027-01-11 in Los Angeles: not due yet there (WD-1).
        assertEquals(CloseResult.NotDueYet, watering.close(plant.id, day("2027-01-12"), COMPLETED, "e1", morning, losAngeles))
        // A due date the schedule does not have (stale screen).
        assertEquals(CloseResult.AlreadyClosed, watering.close(plant.id, day("2027-01-09"), COMPLETED, "e2", morning, seoul))
        assertEquals(CloseResult.NoSchedule, watering.close(noSchedule.id, day("2027-01-12"), COMPLETED, "e3", morning, seoul))
        assertEquals(CloseResult.NoSchedule, watering.close(999, day("2027-01-12"), COMPLETED, "e4", morning, seoul))
        assertFailsWith<IllegalArgumentException> { watering.close(plant.id, day("2027-01-12"), COMPLETED, " ", morning, seoul) }
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.cancel("nope", morning))
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.correct("nope", SKIPPED, morning))

        assertEquals(emptyList(), watering.historyFor(plant.id))
        assertEquals(day("2027-01-12"), due(db, plant.id))
        db.close()
    }

    @Test
    fun cancelReopensTheWateringAndKeepsTheRowMarkedCanceled() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val plant = plantDueOn12th(db)
        watering.close(plant.id, day("2027-01-12"), COMPLETED, "e1", morning, seoul)

        assertEquals(EditResult.Done(day("2027-01-12")), watering.cancel("e1", morning + 60_000))
        repeat(2) { assertEquals(EditResult.Unchanged, watering.cancel("e1", morning + 120_000)) }

        assertEquals(day("2027-01-12"), due(db, plant.id))
        val canceled = watering.historyFor(plant.id).single()
        assertEquals(morning + 60_000, canceled.canceledAtEpochMillis)
        assertNull(watering.editableEvent(plant.id))
        assertEquals(listOf(plant.id), todayTasks(PlantRepository(db).getAll(), WateringScheduleRepository(db).getAll(), day("2027-01-12")).map { it.plant.id })

        // The reopened watering can be closed again; the canceled row stays.
        val again = watering.close(plant.id, day("2027-01-12"), SNOOZED, "e2", morning + 180_000, seoul)
        assertEquals(day("2027-01-13"), assertIs<CloseResult.Closed>(again).nextDueEpochDay)
        assertEquals(listOf("e1" to true, "e2" to false), watering.historyFor(plant.id).map { it.id to it.isCanceled })
        assertEquals("e2", watering.editableEvent(plant.id)?.id)
        db.close()
    }

    @Test
    fun correctionChangesKindAndDueButKeepsInstantAndRecordedDateEvenAfterAZoneChange() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val plant = plantDueOn12th(db, interval = 7)
        // Completed on the 13th (overdue by a day) in Seoul: next 2027-01-20.
        val tap = ms("2027-01-13T01:00:00Z")
        watering.close(plant.id, day("2027-01-12"), COMPLETED, "e1", tap, seoul)
        assertEquals(day("2027-01-20"), due(db, plant.id))

        // Meant to skip: rhythm of the 12th, first date after the 13th = 2027-01-19 (WD-5).
        assertEquals(EditResult.Done(day("2027-01-19")), watering.correct("e1", SKIPPED, ms("2027-01-14T00:00:00Z")))
        assertEquals(EditResult.Unchanged, watering.correct("e1", SKIPPED, ms("2027-01-14T00:01:00Z")))
        // Then snooze: action day 13th + 1.
        assertEquals(EditResult.Done(day("2027-01-14")), watering.correct("e1", SNOOZED, ms("2027-01-14T00:02:00Z")))
        assertEquals(day("2027-01-14"), due(db, plant.id))

        val event = watering.historyFor(plant.id).single()
        assertEquals(SNOOZED, event.kind)
        assertEquals(tap, event.occurredAtEpochMillis)
        assertEquals(RecordedDate.Fixed(day("2027-01-13"), "Asia/Seoul"), event.recordedDate)
        assertEquals(ms("2027-01-14T00:02:00Z"), event.correctedAtEpochMillis)
        assertEquals(day("2027-01-12"), event.closedDueEpochDay)
        assertEquals(day("2027-01-14"), event.dueAfterEpochDay)

        // Canceling a corrected event reopens the original watering.
        assertEquals(EditResult.Done(day("2027-01-12")), watering.cancel("e1", ms("2027-01-14T00:03:00Z")))
        assertEquals(EditResult.Refused(EditRefusal.NOT_LATEST), watering.correct("e1", COMPLETED, ms("2027-01-14T00:04:00Z")))
        assertEquals(day("2027-01-12"), due(db, plant.id))
        db.close()
    }

    @Test
    fun onlyTheLatestEventStillMatchingTheScheduleCanChange() = runBlocking {
        val db = open()
        val watering = WateringRepository(db)
        val schedules = WateringScheduleRepository(db)
        val plant = plantDueOn12th(db)
        watering.close(plant.id, day("2027-01-12"), SNOOZED, "e1", morning, seoul) // -> 13th
        watering.close(plant.id, day("2027-01-13"), COMPLETED, "e2", ms("2027-01-13T00:00:00Z"), seoul) // -> 16th

        assertEquals(EditResult.Refused(EditRefusal.NOT_LATEST), watering.cancel("e1", morning))
        assertEquals(EditResult.Refused(EditRefusal.NOT_LATEST), watering.correct("e1", SKIPPED, morning))
        assertEquals("e2", watering.editableEvent(plant.id)?.id)

        // The user edits the schedule afterwards: e2 no longer set the current due date.
        schedules.save(WateringSchedule(plant.id, 3, day("2027-01-20")))
        assertEquals(EditResult.Refused(EditRefusal.SCHEDULE_CHANGED), watering.cancel("e2", morning))
        assertEquals(EditResult.Refused(EditRefusal.SCHEDULE_CHANGED), watering.correct("e2", SKIPPED, morning))
        assertNull(watering.editableEvent(plant.id))

        // An event stored without the closed due date (record, or a row from before V7) is never editable.
        val other = plantDueOn12th(db, "기록만")
        watering.record(WateringEvent("old", other.id, COMPLETED, morning, recordedDateAt(morning, seoul)))
        assertEquals(EditResult.Refused(EditRefusal.UNKNOWN_CLOSED_DUE), watering.cancel("old", morning))
        assertNull(watering.editableEvent(other.id))

        assertEquals(listOf(false, false), watering.historyFor(plant.id).map { it.isCanceled })
        assertEquals(day("2027-01-20"), due(db, plant.id))
        db.close()
    }

    @Test
    fun closedCanceledAndCorrectedEventsSurviveReopening() = runBlocking {
        val first = open()
        val a = plantDueOn12th(first, "a")
        val b = plantDueOn12th(first, "b")
        WateringRepository(first).apply {
            close(a.id, day("2027-01-12"), COMPLETED, "ea", morning, seoul)
            correct("ea", SKIPPED, morning + 1)
            close(b.id, day("2027-01-12"), SNOOZED, "eb", morning, seoul)
            cancel("eb", morning + 2)
        }
        val before = listOf(a, b).map { WateringRepository(first).historyFor(it.id) }
        first.close()

        val reopened = open()
        val watering = WateringRepository(reopened)
        assertEquals(before, listOf(a, b).map { watering.historyFor(it.id) })
        assertEquals(SKIPPED, watering.historyFor(a.id).single().kind)
        assertEquals(morning + 2, watering.historyFor(b.id).single().canceledAtEpochMillis)
        assertEquals(day("2027-01-15"), due(reopened, a.id))
        assertEquals(day("2027-01-12"), due(reopened, b.id))
        reopened.close()
    }
}
