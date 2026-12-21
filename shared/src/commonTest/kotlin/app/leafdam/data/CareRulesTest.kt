package app.leafdam.data

import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.todayCareTasks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Fertilizing and repotting rules that need no database: values, wire format, today's list, CF-4 days. */
class CareRulesTest {
    private val jan12 = LocalDate(2027, 1, 12).toEpochDays()
    private val monstera = Plant(1, "몬스테라")
    private val stucky = Plant(2, "스투키")

    private fun completion(id: String, type: CareType, at: Long, day: Long = jan12, canceled: Long? = null) =
        CareCompletion(id, 1, type, at, RecordedDate.Fixed(day, "Asia/Seoul"), day, day + 30, canceled)

    @Test
    fun storedNamesAndLimitsAreTheServerContract() {
        assertEquals(listOf("fertilizing", "repotting"), CareType.entries.map { it.stored })
        assertEquals(listOf(365, 1095), CareType.entries.map { it.maxIntervalDays })
        assertEquals(listOf("fertilizing_schedules", "repotting_schedules"), CareType.entries.map { it.scheduleTable.stored })
        assertEquals(CareType.REPOTTING, CareType.fromStored("repotting"))
        assertTrue(SyncTable.FERTILIZING_SCHEDULES.isSchedule && SyncTable.REPOTTING_SCHEDULES.isSchedule && SyncTable.SCHEDULES.isSchedule)
        assertFalse(SyncTable.CARE_COMPLETIONS.isSchedule)
        assertNull(SyncTable.CARE_COMPLETIONS.careType)
        assertNull(SyncTable.SCHEDULES.careType, "watering keeps its own table")
    }

    @Test
    fun aCompletionGoesToTheServerAndComesBackAsTheSameValues() {
        val entity = CareCompletionEntity(
            "c-1", 7, "repotting", 1799712000000, jan12, "Asia/Seoul", jan12 - 2, jan12 + 365, canceledAtEpochMillis = 1799798400000,
        )
        val sent = SyncRows.careCompletion("srv-1", "user-a", "plant-1", entity)
        assertEquals(
            """{"id":"srv-1","user_id":"user-a","plant_id":"plant-1","care_type":"repotting","occurred_at":"2027-01-12T00:00:00Z",""" +
                """"recorded_on":"2027-01-12","recorded_zone_id":"Asia/Seoul","closed_due_on":"2027-01-10","due_after_on":"2028-01-12",""" +
                """"canceled_at":"2027-01-13T00:00:00Z"}""",
            sent.toString(),
        )
        assertEquals(entity.copy(id = "", plantId = 0), rowValues(SyncTable.CARE_COMPLETIONS, sent))
        // The server writes times with an offset; the device reads the same instant.
        val stored = Json.parseToJsonElement(
            sent.toString().replace("2027-01-12T00:00:00Z", "2027-01-12T09:00:00+09:00"),
        ).jsonObject
        assertEquals(entity.copy(id = "", plantId = 0), rowValues(SyncTable.CARE_COMPLETIONS, stored))
    }

    @Test
    fun aCareScheduleIsSentLikeAWateringScheduleAndReadByItsTable() {
        val sent = SyncRows.schedule("plant-1", "user-a", "plant-1", 30, jan12)
        assertEquals(
            """{"id":"plant-1","user_id":"user-a","plant_id":"plant-1","interval_days":30,"next_due_on":"2027-01-12"}""",
            sent.toString(),
        )
        assertEquals(CareScheduleEntity(0, "fertilizing", 30, jan12), rowValues(SyncTable.FERTILIZING_SCHEDULES, sent))
        assertEquals(CareScheduleEntity(0, "repotting", 30, jan12), rowValues(SyncTable.REPOTTING_SCHEDULES, sent))
    }

    @Test
    fun twoDevicesMovingAScheduleToTheSameDateLeaveNothingToPick() {
        val request = buildJsonObject {
            put("table_name", "fertilizing_schedules")
            put("op", "upsert")
            put("row_data", SyncRows.schedule("plant-1", "user-a", "plant-1", 30, jan12 + 30))
        }
        val same = """{"status":"conflict","server_version":3,"row":{"id":"plant-1","user_id":"user-a","plant_id":"plant-1",""" +
            """"interval_days":30,"next_due_on":"2027-02-11","server_version":3,"deleted_at":null}}"""
        assertTrue(alreadyOnServer(request, same))
        assertFalse(alreadyOnServer(request, same.replace("2027-02-11", "2027-02-12")), "another date is the user's pick")
    }

    @Test
    fun aRowThatCannotBeReadIsLeftOutAndCounted() {
        val answer = Json.parseToJsonElement(
            """{"plants": [], "fertilizing_schedules": [{"id": "p", "user_id": "u", "plant_id": "p", "server_version": 1,
                "interval_days": 7, "next_due_on": "2027-01-12"}],
               "care_completions": [{"id": "c", "user_id": "u", "plant_id": "p", "server_version": 1, "care_type": "watering",
                "occurred_at": "2027-01-12T00:00:00Z", "recorded_on": "2027-01-12", "recorded_zone_id": "Asia/Seoul",
                "closed_due_on": "2027-01-12", "due_after_on": "2027-01-19"}]}""",
        ).jsonObject
        val snapshot = serverSnapshotOf(answer)
        assertEquals(listOf(CareScheduleEntity(0, "fertilizing", 7, jan12)), snapshot.careSchedules.map { it.entity })
        assertEquals(emptyList(), snapshot.careCompletions, "an unknown care type is not guessed")
        assertEquals(1, snapshot.unreadable)
    }

    @Test
    fun todaysCareListHasDueAndOverdueOnlyOldestFirst() {
        val schedules = listOf(
            CareSchedule(stucky.id, CareType.REPOTTING, 365, jan12),
            CareSchedule(monstera.id, CareType.FERTILIZING, 30, jan12 + 1),
            CareSchedule(monstera.id, CareType.REPOTTING, 365, jan12 - 3),
            CareSchedule(stucky.id, CareType.FERTILIZING, 30, jan12),
            CareSchedule(99, CareType.FERTILIZING, 30, jan12 - 9),
        )
        assertEquals(
            listOf(
                Triple("몬스테라", CareType.REPOTTING, DueStatus.OVERDUE),
                Triple("스투키", CareType.FERTILIZING, DueStatus.DUE_TODAY),
                Triple("스투키", CareType.REPOTTING, DueStatus.DUE_TODAY),
            ),
            todayCareTasks(listOf(monstera, stucky), schedules, jan12).map { Triple(it.plant.name, it.schedule.type, it.status) },
            "upcoming and other partitions' plants are left out",
        )
        assertEquals(emptyList(), todayCareTasks(listOf(monstera), emptyList(), jan12))
    }

    @Test
    fun sameDayGroupsByTypeAndDayLeavesCanceledOutAndOrdersTiesByServerId() {
        val history = listOf(
            completion("c-x", CareType.FERTILIZING, 1000),
            completion("c-y", CareType.REPOTTING, 1000),
            completion("c-a", CareType.FERTILIZING, 5000),
            completion("c-b", CareType.FERTILIZING, 5000),
            completion("c-gone", CareType.REPOTTING, 2000, canceled = 3000),
            completion("c-old", CareType.FERTILIZING, 1, day = jan12 - 30),
        )
        // c-a is keyed 'zz' on the server and c-b 'aa': c-a is the later one on every device.
        val days = careSameDay(history, mapOf("c-a" to "zz", "c-b" to "aa"))
        assertEquals(1, days.size, "a canceled repotting and a lone day are no repeats")
        assertEquals(CareType.FERTILIZING, days.single().type)
        assertEquals(jan12, days.single().epochDay)
        assertEquals(listOf("c-x", "c-b", "c-a"), days.single().completions.map { it.id })
        assertEquals("c-a", days.single().repeat.id)
    }
}
