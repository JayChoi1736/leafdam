package app.leafdam.data

import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** CF-4 same-day completions and which conflict answers leave nothing to choose (docs/sync-conflicts.md). */
class ConflictRulesTest {
    private fun day(date: String) = LocalDate.parse(date).toEpochDays()

    private fun event(
        id: String,
        at: String,
        date: String,
        kind: WateringEventKind = COMPLETED,
        canceledAt: Long? = null,
    ) = WateringEvent(
        id, 1, kind, Instant.parse(at).toEpochMilliseconds(), RecordedDate.Fixed(day(date), "Asia/Seoul"), canceledAtEpochMillis = canceledAt,
    )

    @Test
    fun twoCompletionsOnOneDayAreKeptTogetherAndTheLaterOneIsTheOneToDelete() {
        val a = event("a", "2027-01-12T01:00:00Z", "2027-01-12")
        val b = event("b", "2027-01-12T01:05:00Z", "2027-01-12")
        val earlier = event("c", "2027-01-05T01:00:00Z", "2027-01-05")
        val days = sameDayCompletions(listOf(b, earlier, a), emptyMap())
        assertEquals(listOf(SameDayCompletions(day("2027-01-12"), listOf(a, b))), days, "history in any order, oldest first")
        assertEquals(b, days.single().repeat)
    }

    @Test
    fun theSameInstantOrdersByServerIdSoBothDevicesDeleteTheSameOne() {
        // The same two records of one millisecond as each device keeps them: its own one under its
        // local id ("w-…", after every server id), the other device's under its server id.
        val first = "30000000-0000-4000-8000-00000000000a"
        val second = "30000000-0000-4000-8000-00000000000b"
        val at = "2027-01-12T01:00:00.123Z"
        val deviceA = listOf(event("w-1-20830-1799708400123-101", at, "2027-01-12"), event(second, at, "2027-01-12"))
        val idsA = mapOf("w-1-20830-1799708400123-101" to first, second to second)
        val deviceB = listOf(event(first, at, "2027-01-12"), event("w-1-20830-1799708400123-202", at, "2027-01-12"))
        val idsB = mapOf(first to first, "w-1-20830-1799708400123-202" to second)

        for (order in listOf<(List<WateringEvent>) -> List<WateringEvent>>({ it }, { it.reversed() })) {
            val repeatA = sameDayCompletions(order(deviceA), idsA).single().repeat
            val repeatB = sameDayCompletions(order(deviceB), idsB).single().repeat
            assertEquals(second, idsA.getValue(repeatA.id), "device A deletes the other device's record")
            assertEquals(second, idsB.getValue(repeatB.id), "device B deletes its own: the same server row")
        }
        assertEquals(
            listOf(first, second),
            sameDayCompletions(deviceA, idsA).single().events.map { idsA.getValue(it.id) },
            "the one left is the same on both",
        )
    }

    @Test
    fun withoutServerIdsTheSameInstantOrdersByLocalId() {
        val x = event("x", "2027-01-12T01:00:00Z", "2027-01-12")
        val y = event("y", "2027-01-12T01:00:00Z", "2027-01-12")
        assertEquals(y, sameDayCompletions(listOf(y, x), emptyMap()).single().repeat)
        assertEquals(y, sameDayCompletions(listOf(x, y), emptyMap()).single().repeat)
    }

    @Test
    fun onlyActiveCompletionsWithAFixedDateCount() {
        val done = event("done", "2027-01-12T01:00:00Z", "2027-01-12")
        fun days(other: WateringEvent) = sameDayCompletions(listOf(done, other), emptyMap())
        assertEquals(emptyList(), days(event("c", "2027-01-12T02:00:00Z", "2027-01-12", canceledAt = 1)))
        assertEquals(emptyList(), days(event("s", "2027-01-12T02:00:00Z", "2027-01-12", SNOOZED)))
        assertEquals(emptyList(), days(event("k", "2027-01-12T02:00:00Z", "2027-01-12", SKIPPED)))
        assertEquals(emptyList(), days(event("next", "2027-01-12T16:00:00Z", "2027-01-13")))
        val legacy = WateringEvent("old", 1, COMPLETED, Instant.parse("2027-01-12T02:00:00Z").toEpochMilliseconds(), RecordedDate.Legacy)
        assertEquals(emptyList(), days(legacy), "a legacy date is not fixed, so it is no repeat")
    }

    @Test
    fun threeDevicesOnOneDayMakeOneDayOfThree() {
        val events = listOf("1", "2", "3").map { event(it, "2027-01-12T0$it:00:00Z", "2027-01-12") }
        val days = sameDayCompletions(events.reversed(), emptyMap())
        assertEquals(1, days.size)
        assertEquals(events, days.single().events)
        assertEquals("3", days.single().repeat.id)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun upsert(table: String, rowData: String) =
        json("""{"table_name": "$table", "op": "upsert", "base_version": 1, "row_data": $rowData}""")

    private fun conflict(row: String) = """{"status": "conflict", "server_version": 2, "row": $row}"""

    private val schedule = """{"id": "p", "user_id": "u", "plant_id": "p", "interval_days": 7, "next_due_on": "2027-01-19"}"""

    @Test
    fun aConflictWithExactlyTheValuesSentLeavesNothingToChoose() {
        val stored = """{"id": "p", "user_id": "u", "plant_id": "p", "interval_days": 7, "next_due_on": "2027-01-19",
            "created_at": "2027-01-05T01:00:00+00:00", "updated_at": "2027-01-12T01:00:00+00:00", "server_version": 2, "deleted_at": null}"""
        assertTrue(alreadyOnServer(upsert("watering_schedules", schedule), conflict(stored)), "SYNC-05: both devices moved the schedule to the same date")
    }

    @Test
    fun aTimeWrittenAnotherWayIsTheSameValue() {
        val sent = """{"id": "e", "user_id": "u", "plant_id": "p", "request_id": "r", "kind": "completed",
            "occurred_at": "2027-01-12T01:00:00Z", "recorded_on": "2027-01-12", "recorded_zone_id": "Asia/Seoul",
            "closed_due_on": "2027-01-12", "due_after_on": "2027-01-19", "canceled_at": "2027-01-12T02:00:00.5Z", "corrected_at": null}"""
        val stored = """{"id": "e", "user_id": "u", "plant_id": "p", "request_id": "r", "kind": "completed",
            "occurred_at": "2027-01-12T10:00:00+09:00", "recorded_on": "2027-01-12", "recorded_zone_id": "Asia/Seoul",
            "closed_due_on": "2027-01-12", "due_after_on": "2027-01-19", "canceled_at": "2027-01-12T02:00:00.500000+00:00",
            "corrected_at": null, "server_version": 2, "deleted_at": null}"""
        assertTrue(alreadyOnServer(upsert("care_events", sent), conflict(stored)))
    }

    @Test
    fun anyOtherDifferenceIsLeftToTheUser() {
        val sentNote = """{"id": "g", "user_id": "u", "plant_id": "p", "record_date": "2027-01-12", "memo": "물 300ml",
            "client_created_at": "2027-01-12T01:00:00Z", "client_updated_at": "2027-01-12T02:00:00Z"}"""
        fun storedNote(memo: String, date: String = "2027-01-12", deletedAt: String = "null") =
            """{"id": "g", "user_id": "u", "plant_id": "p", "record_date": "$date", "memo": "$memo",
            "client_created_at": "2027-01-12T01:00:00+00:00", "client_updated_at": "2027-01-12T02:00:00+00:00",
            "server_version": 2, "deleted_at": $deletedAt}"""
        val note = upsert("growth_records", sentNote)
        assertTrue(alreadyOnServer(note, conflict(storedNote("물 300ml"))), "control: the same note")
        assertFalse(alreadyOnServer(note, conflict(storedNote("물 500ml"))), "SYNC-06: another memo")
        assertFalse(alreadyOnServer(note, conflict(storedNote("물 300ml", date = "2027-01-11"))), "CF-1: another field is no merge either")
        assertFalse(alreadyOnServer(note, conflict(storedNote("물 300ml", deletedAt = "\"2027-01-12T03:00:00+00:00\""))), "deleted there (CF-2)")
        assertFalse(alreadyOnServer(note, """{"status": "conflict", "server_version": null, "row": null}"""), "no row there")
        assertFalse(alreadyOnServer(note, conflict("""{"id": "g", "server_version": 2}""")), "an answer that cannot be read")
        assertFalse(alreadyOnServer(upsert("plants", """{"id": "p", "user_id": "u", "name": "몬스테라", "location": "거실"}"""),
            conflict("""{"id": "p", "user_id": "u", "name": "몬스테라", "location": null, "server_version": 2, "deleted_at": null}""")),
            "a location cleared on the other device is a difference")
    }

    @Test
    fun aDeleteIsDoneWhenTheRowIsDeletedThereAndAConflictWhenItChanged() {
        val delete = json("""{"table_name": "care_events", "op": "delete", "base_version": 1, "row_data": {"id": "e", "user_id": "u"}}""")
        assertTrue(alreadyOnServer(delete, conflict("""{"id": "e", "user_id": "u", "server_version": 2, "deleted_at": "2027-01-12T03:00:00+00:00"}""")))
        assertFalse(alreadyOnServer(delete, conflict("""{"id": "e", "user_id": "u", "server_version": 2, "deleted_at": null}""")))
    }
}
