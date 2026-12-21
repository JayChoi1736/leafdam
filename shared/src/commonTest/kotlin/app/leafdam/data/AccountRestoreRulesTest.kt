package app.leafdam.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

private const val PLANT = "11111111-1111-4111-8111-111111111111"
private const val EVENT = "2e2e2e2e-2e2e-4e2e-8e2e-2e2e2e2e2e2e"
private const val COMPLETION = "33333333-3333-4333-8333-333333333333"
private const val RECORD_1 = "44444444-4444-4444-8444-444444444441"
private const val RECORD_2 = "44444444-4444-4444-8444-444444444442"
private const val PHOTO_1 = "55555555-5555-4555-8555-555555555551"
private const val PHOTO_2 = "55555555-5555-4555-8555-555555555552"
private const val OTHER = "99999999-9999-4999-8999-999999999999"
private const val PHOTO_PATH = "photos/$PHOTO_1.png"

/** Reading an export back (docs/export-format.md): the manifest check and `data.json` as a whole. */
class AccountRestoreRulesTest {
    private val hash = "a".repeat(64)
    private val files = listOf(ExportFile("data.json", "b".repeat(64), 1234), ExportFile(PHOTO_PATH, "c".repeat(64), 8))
    private val manifest = exportManifest(hash, 1799708400000L, files)

    private fun check(manifest: String?, entries: List<ExportFile> = files) = checkExportManifest(manifest, entries, hash)

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))

    @Test
    fun aManifestMadeByTheExportPassesWithItsEntriesInAnyOrderAndUnknownKeys() {
        assertNull(check(manifest.toString()))
        assertNull(check(manifest.toString(), files.reversed()))
        assertNull(check(manifest.with("note", JsonPrimitive("added by a later version")).toString()))
    }

    @Test
    fun eachRefusalHasItsReason() {
        val damaged = RestoreRefusal.DAMAGED
        val cases = mapOf(
            "no manifest" to (check(null) to damaged),
            "not JSON" to (check("not json {") to damaged),
            "JSON that is not an object" to (check("[1]") to damaged),
            "another format" to (check(manifest.with("format", JsonPrimitive("other-export")).toString()) to damaged),
            "version 2, hashes and account wrong too" to (
                checkExportManifest(
                    manifest.with("format_version", JsonPrimitive(2)).toString(),
                    listOf(ExportFile("data.json", "0".repeat(64), 1)),
                    "f".repeat(64),
                ) to RestoreRefusal.UNSUPPORTED_VERSION
                ),
            "version as text" to (check(manifest.with("format_version", JsonPrimitive("1")).toString()) to damaged),
            "another account" to (check(manifest.with("account_hash", JsonPrimitive("f".repeat(64))).toString()) to RestoreRefusal.OTHER_ACCOUNT),
            "a sha256 that differs" to (check(manifest.toString(), listOf(files[0], files[1].copy(sha256 = "d".repeat(64)))) to damaged),
            "a byte_size that differs" to (check(manifest.toString(), listOf(files[0], files[1].copy(byteSize = 9))) to damaged),
            "a listed file missing from the ZIP" to (check(manifest.toString(), listOf(files[0])) to damaged),
            "an extra ZIP entry" to (check(manifest.toString(), files + ExportFile("photos/extra.png", "e".repeat(64), 3)) to damaged),
            "an entry twice" to (check(manifest.toString(), files + files[1]) to damaged),
            "data.json not listed" to (check(exportManifest(hash, 1799708400000L, listOf(files[1])).toString(), listOf(files[1])) to damaged),
        )
        cases.forEach { (case, outcome) -> assertEquals(outcome.second, outcome.first, case) }
    }

    private val data: JsonObject = Json.parseToJsonElement(
        """
        {
          "exported_by": "a later version",
          "plants": [{"id": "$PLANT", "name": "몬스테라", "location": "거실", "favorite": true}],
          "watering_schedules": [{"id": "$PLANT", "plant_id": "$PLANT", "interval_days": 3, "next_due_on": "2027-01-15"}],
          "fertilizing_schedules": [{"id": "$PLANT", "plant_id": "$PLANT", "interval_days": 30, "next_due_on": "2027-02-11"}],
          "repotting_schedules": [{"id": "$PLANT", "plant_id": "$PLANT", "interval_days": 365, "next_due_on": "2027-01-12"}],
          "care_events": [{
            "id": "$EVENT", "plant_id": "$PLANT", "kind": "completed", "occurred_at": "2027-01-11T23:00:00Z",
            "recorded_on": "2027-01-12", "recorded_zone_id": "Asia/Seoul", "closed_due_on": "2027-01-12",
            "due_after_on": "2027-01-15", "canceled_at": "2027-01-12T00:00:00Z", "corrected_at": null
          }],
          "care_completions": [{
            "id": "$COMPLETION", "plant_id": "$PLANT", "care_type": "fertilizing", "occurred_at": "2027-01-12T01:00:00Z",
            "recorded_on": "2027-01-12", "recorded_zone_id": "Asia/Seoul", "closed_due_on": "2027-01-12",
            "due_after_on": "2027-02-11", "canceled_at": null
          }],
          "growth_records": [
            {"id": "$RECORD_1", "plant_id": "$PLANT", "record_date": "2027-01-12", "memo": "새 잎",
             "client_created_at": "2027-01-11T23:00:00Z", "client_updated_at": null},
            {"id": "$RECORD_2", "plant_id": "$PLANT", "record_date": "2027-01-12", "memo": "",
             "client_created_at": "2027-01-11T23:01:00Z", "client_updated_at": "2027-01-12T00:00:00Z"}
          ],
          "growth_photos": [
            {"id": "$PHOTO_1", "record_id": "$RECORD_1", "mime_type": "image/png", "byte_size": 8,
             "client_added_at": "2027-01-11T23:00:00Z", "file": "$PHOTO_PATH"},
            {"id": "$PHOTO_2", "record_id": "$RECORD_2", "mime_type": "image/jpeg", "byte_size": 5,
             "client_added_at": "2027-01-11T23:01:00Z", "file": null}
          ]
        }
        """,
    ).jsonObject

    private val paths = files.map { it.path }.toSet()

    @Test
    fun dataJsonReadsToTheValuesTheDeviceKeeps() {
        val read = restoreDataOf(data.toString(), paths)
        fun <T> List<RestoreRow<T>>.lines() = map { Triple(it.id, it.plantId, it.values) }

        assertEquals(listOf(Triple(PLANT, null, PlantEntity(name = "몬스테라", location = "거실"))), read.plants.lines())
        assertEquals(listOf(Triple(PLANT, PLANT, WateringScheduleEntity(0, 3, 20833))), read.schedules.lines())
        assertEquals(
            listOf(Triple(PLANT, PLANT, CareScheduleEntity(0, "fertilizing", 30, 20860)), Triple(PLANT, PLANT, CareScheduleEntity(0, "repotting", 365, 20830))),
            read.careSchedules.lines(),
        )
        val canceled = WateringEventEntity("", 0, 1799708400000L, "completed", 20830, "Asia/Seoul", 20830, 20833, 1799712000000L, null)
        assertEquals(listOf(Triple(EVENT, PLANT, canceled)), read.events.lines())
        val completion = CareCompletionEntity("", 0, "fertilizing", 1799715600000L, 20830, "Asia/Seoul", 20830, 20860, null)
        assertEquals(listOf(Triple(COMPLETION, PLANT, completion)), read.careCompletions.lines())
        assertEquals(
            listOf(
                Triple(RECORD_1, PLANT, GrowthRecordEntity("", 0, 20830, "새 잎", 1799708400000L, null)),
                Triple(RECORD_2, PLANT, GrowthRecordEntity("", 0, 20830, "", 1799708460000L, 1799712000000L)),
            ),
            read.growthRecords.lines(),
        )
        assertEquals(
            listOf(
                listOf(PHOTO_1, RECORD_1, PHOTO_PATH, GrowthPhotoEntity("", "", "", "image/png", 8, 1799708400000L)),
                listOf(PHOTO_2, RECORD_2, null, GrowthPhotoEntity("", "", "", "image/jpeg", 5, 1799708460000L)),
            ),
            read.photos.map { listOf(it.id, it.recordId, it.file, it.values) },
        )
    }

    /** [data] with [key] of row [index] of [table] set to [value], or taken out when null. */
    private fun changed(table: String, index: Int, key: String, value: String?): JsonObject {
        val rows = data.getValue(table).jsonArray.toMutableList()
        val row = rows[index].jsonObject
        rows[index] = if (value == null) JsonObject(row - key) else JsonObject(row + (key to JsonPrimitive(value)))
        return JsonObject(data + (table to JsonArray(rows)))
    }

    @Test
    fun aFileThatCannotBeRestoredWholeIsRejected() {
        val duplicated = data.getValue("care_events").jsonArray.let { JsonArray(it + it) }
        val cases = mapOf(
            "an array missing" to JsonObject(data - "care_completions"),
            "a column missing" to changed("growth_records", 0, "record_date", null),
            "an id that is not a UUID" to changed("care_events", 0, "id", "w-a1"),
            "a UUID in capitals, which the server would answer in lowercase" to changed("care_events", 0, "id", EVENT.uppercase()),
            "an id twice in one array" to JsonObject(data + ("care_events" to duplicated)),
            "a plant_id the file lacks" to changed("care_completions", 0, "plant_id", OTHER),
            "a schedule whose id is not its plant's" to changed("watering_schedules", 0, "id", OTHER),
            "a photo of a growth record the file lacks" to changed("growth_photos", 1, "record_id", OTHER),
            "a photo file the manifest does not list" to changed("growth_photos", 0, "file", "photos/$OTHER.png"),
            "two photos naming one file" to changed("growth_photos", 1, "file", PHOTO_PATH),
        )
        cases.forEach { (case, json) -> assertFails(case) { restoreDataOf(json.toString(), paths) } }
    }
}
