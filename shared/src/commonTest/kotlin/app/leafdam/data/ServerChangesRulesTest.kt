package app.leafdam.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private const val USER = "11111111-1111-1111-1111-111111111111"
private const val PLANT = "aaaaaaaa-0000-4000-8000-000000000001"
private const val EVENT = "bbbbbbbb-0000-4000-8000-000000000002"
private const val RECORD = "dddddddd-0000-4000-8000-000000000004"

/** How rpc/read_own_rows is read into the device's values (docs/sync-pull.md); no database. */
class ServerChangesRulesTest {
    private fun snapshot(answer: String) = serverSnapshotOf(Json.parseToJsonElement(answer).jsonObject)

    @Test
    fun everyTableIsReadInTheDevicesUnits() {
        // As PostgreSQL writes timestamptz into JSON: an offset, and microseconds when there are any.
        val rows = snapshot(
            """{
            "plants": [{"id": "$PLANT", "user_id": "$USER", "name": "몬스테라", "location": null,
                        "created_at": "2027-01-11T23:00:00.123456+00:00", "updated_at": "2027-01-11T23:00:00.123456+00:00",
                        "server_version": 3, "deleted_at": null}],
            "watering_schedules": [{"id": "$PLANT", "user_id": "$USER", "plant_id": "$PLANT", "interval_days": 7,
                                    "next_due_on": "2027-01-19", "server_version": 2, "deleted_at": null}],
            "care_events": [{"id": "$EVENT", "user_id": "$USER", "plant_id": "$PLANT", "request_id": "$EVENT",
                             "kind": "skipped", "occurred_at": "2027-01-12T08:00:00+09:00", "recorded_on": "2027-01-12",
                             "recorded_zone_id": "Asia/Seoul", "closed_due_on": "2027-01-12", "due_after_on": "2027-01-19",
                             "canceled_at": null, "corrected_at": "2027-01-11T23:01:40.5+00:00", "server_version": 1, "deleted_at": null},
                            {"id": "$RECORD", "user_id": "$USER", "plant_id": "$PLANT", "request_id": "$RECORD",
                             "kind": "completed", "occurred_at": "2026-12-01T01:00:00+00:00", "recorded_on": null,
                             "recorded_zone_id": null, "closed_due_on": null, "due_after_on": null,
                             "canceled_at": null, "corrected_at": null, "server_version": 1, "deleted_at": null}],
            "growth_records": [{"id": "$RECORD", "user_id": "$USER", "plant_id": "$PLANT", "record_date": "2027-01-12",
                                "memo": "새 잎", "client_created_at": "2027-01-11T23:00:00+00:00", "client_updated_at": null,
                                "server_version": 4, "deleted_at": "2027-01-12T00:00:00.5+00:00"}],
            "growth_photos": [{"id": "$EVENT", "user_id": "$USER", "record_id": "$RECORD", "mime_type": "image/jpeg",
                               "byte_size": 2048, "client_added_at": "2027-01-11T23:00:00+00:00", "upload_state": "uploaded",
                               "object_path": "$USER/$EVENT", "server_version": 2, "deleted_at": null},
                              {"id": "$PLANT", "user_id": "$USER", "record_id": "$RECORD", "mime_type": null,
                               "byte_size": 10, "client_added_at": "2027-01-11T23:00:00+00:00", "upload_state": "pending",
                               "object_path": null, "server_version": 1, "deleted_at": null}]
            }""",
        )
        val plant = rows.plants.single()
        assertEquals(PLANT, plant.id)
        assertEquals(USER, plant.userId)
        assertEquals(3L, plant.version)
        assertFalse(plant.deleted)
        assertNull(plant.plantId)
        assertEquals(1799708400123, plant.createdAt, "kept to give new plants their local numbers in the server's order")
        assertEquals(PlantEntity(0, "몬스테라", null, null), plant.entity)

        val schedule = rows.schedules.single()
        assertNull(schedule.createdAt, "not given")
        assertEquals(PLANT, schedule.plantId)
        assertEquals(WateringScheduleEntity(0, 7, 20837), schedule.entity)

        val (event, legacy) = rows.events
        assertEquals(PLANT, event.plantId)
        assertEquals(
            WateringEventEntity("", 0, 1799708400000, "skipped", 20830, "Asia/Seoul", 20830, 20837, null, 1799708500500),
            event.entity,
        )
        assertEquals(WateringEventEntity("", 0, 1796086800000, "completed", null, null), legacy.entity, "recorded before V5 and V7")

        val record = rows.growthRecords.single()
        assertTrue(record.deleted, "a tombstone")
        assertEquals(4L, record.version)
        assertEquals(GrowthRecordEntity("", 0, 20830, "새 잎", 1799708400000, null), record.entity)

        // A photo hangs under its record, not a plant; the picker URI never comes from the server.
        val (photo, pending) = rows.photos
        assertNull(photo.plantId)
        assertEquals(EVENT to 2L, photo.id to photo.version)
        assertEquals(RECORD, photo.entity.recordId)
        assertTrue(photo.entity.uploaded)
        assertEquals("$USER/$EVENT", photo.entity.objectPath, "the path its metadata names; the file comes from there")
        assertEquals(GrowthPhotoEntity("", "", "", "image/jpeg", 2048, 1799708400000), photo.entity.entity)
        assertFalse(pending.entity.uploaded, "its object is not up: another device does not take it in")
        assertNull(pending.entity.objectPath)
        assertEquals(0, rows.unreadable)
    }

    @Test
    fun aRowThatCannotBeReadIsLeftOutAndCounted() {
        val rows = snapshot(
            """{
            "plants": [{"id": "$PLANT", "user_id": "$USER", "name": "몬스테라", "server_version": 1},
                       {"id": "$EVENT", "user_id": "$USER", "name": "버전 없음"},
                       {"id": "$RECORD", "name": "주인 없음", "server_version": 1}],
            "watering_schedules": [{"id": "$PLANT", "user_id": "$USER", "plant_id": "$PLANT", "interval_days": 7,
                                    "next_due_on": "2027-13-01", "server_version": 1}],
            "care_events": [{"id": "$EVENT", "user_id": "$USER", "plant_id": "$PLANT", "kind": "watered",
                             "occurred_at": "2027-01-11T23:00:00+00:00", "server_version": 1},
                            {"id": "$EVENT", "user_id": "$USER", "plant_id": "$PLANT", "kind": "completed",
                             "occurred_at": "2027-01-11T23:00:00+00:00", "recorded_on": "2027-01-12", "server_version": 1}],
            "growth_records": [{"id": "$RECORD", "user_id": "$USER", "plant_id": "$PLANT", "record_date": "2027-01-12",
                                "memo": "시각 없음", "server_version": 1}],
            "growth_photos": [{"id": "$EVENT", "user_id": "$USER", "record_id": "$RECORD", "upload_state": "uploaded",
                               "client_added_at": "2027-01-11T23:00:00+00:00", "server_version": 1}]
            }""",
        )
        assertEquals(listOf("몬스테라"), rows.plants.map { it.entity.name })
        assertEquals(emptyList(), rows.schedules)
        assertEquals(emptyList(), rows.events)
        assertEquals(emptyList(), rows.growthRecords)
        assertEquals(emptyList(), rows.photos)
        assertEquals(
            7,
            rows.unreadable,
            "no version, no owner, a bad date, an unknown kind, half a recorded date, no creation time, a photo without its size",
        )
    }

    @Test
    fun aMissingTableReadsAsEmpty() {
        val rows = snapshot("""{"plants": []}""")
        assertEquals(0, rows.plants.size + rows.schedules.size + rows.events.size + rows.growthRecords.size + rows.photos.size + rows.unreadable)
    }

    @Test
    fun aPullChangedSomethingOnlyWhenItWroteOrRemovedARow() {
        assertFalse(PullResult(0, 0, 3, emptyList()).changed, "held back only: the screens have nothing new")
        assertTrue(PullResult(1, 0, 0, emptyList()).changed)
        assertTrue(PullResult(0, 1, 0, emptyList()).changed)
    }
}
