package app.leafdam

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextClearance
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.SyncState
import app.leafdam.ui.EMPTY_VALUE
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER_A = "11111111-1111-1111-1111-111111111111"
private const val EMAIL_A = "a@leafdam.test"
private const val PLANT = "aaaaaaaa-0000-4000-8000-000000000001"
private const val NOTE = "dddddddd-0000-4000-8000-000000000004"
private const val WATERED_A = "bbbbbbbb-0000-4000-8000-00000000000a"
private const val WATERED_B = "bbbbbbbb-0000-4000-8000-00000000000b"

/**
 * The real activity, Room file and change queue against a fake server with sync_write's version
 * rules (docs/sync-conflicts.md). CF-1: a change that meets another device's newer one shows the
 * device's own value, says that it was not sent and leads to the comparison of both values; the
 * other value replaces this one with nothing sent, this device's value goes out on the server's
 * version. CF-2 and CF-3: a deletion that met a change waits the same way, and deletes only after a
 * second question. CF-4: two completions of one day say so, and "하나 지우기" deletes the later one
 * here and on the server after a question.
 */
class SyncConflictTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val online = MutableStateFlow(true)
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedOnline = LeafdamEnvironment.online

    /** The server's rows by (table, id), each with server_version and deleted_at; another device changes them in the test. */
    private val rows = mutableMapOf<Pair<String, String>, JSONObject>()

    /** Every sync_write that reached the server and was judged: (request_id, request). */
    private val writes = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    private val answers = mutableMapOf<String, String>()

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    private fun put(table: String, row: JSONObject) {
        rows[table to row.getString("id")] = row.put("user_id", USER_A).put("deleted_at", row.opt("deleted_at") ?: JSONObject.NULL)
    }

    /** Another device changes [column] of a row: its version goes up by one. */
    @Synchronized
    private fun changeElsewhere(table: String, id: String, column: String, value: String) {
        val row = rows.getValue(table to id)
        row.put(column, value).put("server_version", row.getLong("server_version") + 1)
    }

    @Synchronized
    private fun readOwnRows(): String = JSONObject().apply {
        for (table in listOf("plants", "watering_schedules", "care_events", "growth_records", "growth_photos")) {
            put(table, JSONArray(rows.filterKeys { it.first == table }.values.map { JSONObject(it.toString()) }))
        }
    }.toString()

    /** sync_write's rules: the current version or a conflict with the server's row; every answer kept per request_id. */
    @Synchronized
    private fun syncWrite(call: JSONObject): String {
        val requestId = call.getString("request_id")
        answers[requestId]?.let { return it }
        writes += requestId to call
        val table = call.getString("table_name")
        val rowData = call.getJSONObject("row_data")
        val key = table to rowData.getString("id")
        val base = if (call.isNull("base_version")) null else call.getLong("base_version")
        val current = rows[key]
        val answer = if ((base == null && current != null) || (base != null && current?.getLong("server_version") != base)) {
            JSONObject().put("status", "conflict").put("server_version", current?.get("server_version") ?: JSONObject.NULL)
                .put("row", current?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
                .apply { if (table == "plants" && call.getString("op") == "delete") put("children", childrenOf(rowData.getString("id"))) }
        } else {
            val written = JSONObject((current ?: JSONObject().put("created_at", "2027-01-12T00:00:00+00:00")).toString())
            if (call.getString("op") == "delete") {
                written.put("deleted_at", "2027-01-12T00:30:00+00:00")
            } else {
                rowData.keys().forEach { written.put(it, rowData.get(it)) }
                written.put("deleted_at", JSONObject.NULL)
            }
            written.put("server_version", (current?.getLong("server_version") ?: 0) + 1)
            rows[key] = written
            JSONObject().put("status", "applied").put("server_version", written.getLong("server_version")).put("row", JSONObject(written.toString()))
        }
        return answer.toString().also { answers[requestId] = it }
    }

    /** What the server still has under a plant, sent with a refused deletion of it. */
    private fun childrenOf(plant: String) = JSONObject().apply {
        for (table in listOf("watering_schedules", "care_events", "growth_records", "growth_photos")) {
            put(table, JSONArray(rows.filter { (key, row) -> key.first == table && row.optString("plant_id") == plant && row.isNull("deleted_at") }.values.map { JSONObject(it.toString()) }))
        }
    }

    private val fakeServer = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        when {
            request.url.encodedPath.endsWith("/token") -> respond(
                """{"access_token":"${jwt(USER_A)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-a",""" +
                    """"user":{"id":"$USER_A","aud":"authenticated","role":"authenticated","email":"$EMAIL_A"}}""",
                HttpStatusCode.OK,
                json,
            )
            request.url.encodedPath.endsWith("/rpc/read_own_rows") -> respond(readOwnRows(), HttpStatusCode.OK, json)
            request.url.encodedPath.endsWith("/rpc/sync_write") -> respond(syncWrite(JSONObject(body)), HttpStatusCode.OK, json)
            else -> error("unexpected request ${request.url}")
        }
    }

    @Before
    fun freshInstall() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.online = { online }
        // 2027-01-12 09:00 in Seoul.
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-12T00:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
        // What another device of the account already sent: 몬스테라, watered every 7 days, and a growth note.
        put("plants", JSONObject().put("id", PLANT).put("name", "몬스테라").put("location", "거실").put("server_version", 1)
            .put("created_at", "2027-01-05T00:00:00+00:00"))
        put("watering_schedules", JSONObject().put("id", PLANT).put("plant_id", PLANT).put("interval_days", 7)
            .put("next_due_on", "2027-01-19").put("server_version", 1))
        put("growth_records", JSONObject().put("id", NOTE).put("plant_id", PLANT).put("record_date", "2027-01-10").put("memo", "흙 마름")
            .put("client_created_at", "2027-01-10T01:00:00+00:00").put("client_updated_at", JSONObject.NULL).put("server_version", 1))
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        kotlinx.coroutines.runBlocking { WateringReminders.sync(context) }
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
        LeafdamEnvironment.online = savedOnline
        LeafdamEnvironment.clock = AppClock.System
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private fun assertNoTag(tag: String) = assertFalse(tag, compose.isShown(tag))

    private fun note(memo: String) = listOf("날짜", "1월 10일 (일)", "메모", memo)

    private fun signInAndOpenThePlant() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plants-empty")
        compose.signInAs(EMAIL_A, "local-only-pw", USER_A)
        compose.openTab(Tab.PLANTS)
        compose.awaitText("plant-item-1", "몬스테라")
        compose.tap("plant-item-1")
        compose.awaitText("detail-name", "몬스테라")
    }

    /** Two devices completed today's watering offline, at 08:00 and 08:05 in Seoul (SYNC-05). */
    private fun wateredTwiceToday() {
        for ((id, at) in listOf(WATERED_A to "2027-01-11T23:00:00+00:00", WATERED_B to "2027-01-11T23:05:00+00:00")) {
            put(
                "care_events",
                JSONObject().put("id", id).put("plant_id", PLANT).put("request_id", id).put("kind", "completed")
                    .put("occurred_at", at).put("recorded_on", "2027-01-12").put("recorded_zone_id", "Asia/Seoul")
                    .put("closed_due_on", "2027-01-12").put("due_after_on", "2027-01-19").put("canceled_at", JSONObject.NULL)
                    .put("corrected_at", JSONObject.NULL).put("server_version", 1),
            )
        }
    }

    @Synchronized
    private fun serverRow(table: String, id: String): JSONObject = JSONObject(rows.getValue(table to id).toString())

    @Test
    fun aChangeThatMetANewerOneShowsBothValuesAndThePickEndsTheSameOnTheServer() {
        signInAndOpenThePlant()
        compose.awaitText("growth-0", "흙 마름")
        assertNoTag("open-conflicts")

        // Another device changes the note first; this device, which has not read it, changes it too (SYNC-06).
        changeElsewhere("growth_records", NOTE, "memo", "물 500ml")
        compose.tap("growth-0")
        compose.type("growth-memo", "물 300ml")
        compose.tap("save")

        // The later device keeps its value, says it was not sent, and shows the way to pick.
        compose.awaitText("sync-growth-0", syncLabel(SyncState.CONFLICT))
        compose.awaitText("growth-0", "물 300ml")
        compose.awaitText("open-conflicts", "기록 1건 비교하기")
        assertEquals("물 500ml", serverRow("growth_records", NOTE).getString("memo"))
        val sent = writes.size

        // The comparison shows both whole values, and leaving it picks nothing.
        compose.tap("open-conflicts")
        compose.awaitText("conflict-text", "메모가 두 기기에서 다르게 바뀌었어요.")
        compose.tap("take-theirs")
        compose.tap("back")
        compose.awaitText("growth-0", "물 300ml")
        assertEquals("물 500ml", serverRow("growth_records", NOTE).getString("memo"))
        assertEquals("nothing is sent before the pick", sent, writes.size)

        // The user takes the other device's.
        compose.tap("open-conflicts")
        compose.awaitConflict(mine = note("물 300ml"), theirs = note("물 500ml"))
        compose.settleConflict("take-theirs")
        compose.awaitText("detail-name", "몬스테라")
        compose.awaitText("growth-0", "물 500ml")
        compose.awaitGone("sync-growth-0")
        assertNoTag("open-conflicts")
        Thread.sleep(500)
        assertEquals("taking the other value sends nothing", sent, writes.size)

        // The plant this time: other fields changed (name there, location here), and the user keeps this device's.
        changeElsewhere("plants", PLANT, "name", "몬스테라 큰 화분")
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-location", "베란다")
        compose.tap("save")
        compose.awaitText("sync-detail-plant", syncLabel(SyncState.CONFLICT))
        compose.awaitText("detail-location", "베란다")
        compose.awaitText("detail-name", "몬스테라")
        compose.tap("open-conflicts")
        compose.awaitConflict(mine = listOf("이름", "몬스테라", "장소", "베란다"), theirs = listOf("이름", "몬스테라 큰 화분", "장소", "거실"))
        val firstTry = writes.last().first
        compose.settleConflict("keep-mine")
        compose.awaitText("detail-location", "베란다")
        compose.awaitGone("sync-detail-plant")
        assertNoTag("open-conflicts")
        val (requestId, request) = writes.last()
        assertNotEquals("the pick goes out as a new change", firstTry, requestId)
        assertEquals(2L, request.getLong("base_version"))
        val plant = serverRow("plants", PLANT)
        assertEquals(listOf("몬스테라", "베란다", "3"), listOf(plant.getString("name"), plant.getString("location"), plant.get("server_version").toString()))
    }

    /** An empty value and the same words typed by the user are two values: the page tells them apart and the pick decides. */
    @Test
    fun anEmptyValueIsToldApartFromTheSameWordsTypedElsewhere() {
        signInAndOpenThePlant()
        changeElsewhere("plants", PLANT, "location", EMPTY_VALUE)
        compose.tapInPlantMenu("edit-plant")
        compose.node("plant-location").performTextClearance()
        compose.tap("save")
        compose.awaitText("sync-detail-plant", syncLabel(SyncState.CONFLICT))
        compose.tap("open-conflicts")
        compose.awaitText("conflict-text", "장소가 두 기기에서 다르게 바뀌었어요. 이 기기에는 장소가 비어 있어요.")
        compose.awaitConflict(mine = listOf("이름", "몬스테라", "장소", EMPTY_VALUE), theirs = listOf("이름", "몬스테라", "장소", EMPTY_VALUE))
        compose.awaitTag("conflict-mine-empty")
        assertNoTag("conflict-theirs-empty")
        compose.settleConflict("keep-mine")
        compose.awaitGone("sync-detail-plant")
        assertTrue("the empty place is what was kept", serverRow("plants", PLANT).isNull("location"))

        // The memo, the other way round: emptied there, the old words for an empty memo typed here.
        compose.awaitText("growth-0", "흙 마름")
        changeElsewhere("growth_records", NOTE, "memo", "")
        compose.tap("growth-0")
        compose.type("growth-memo", "메모 없음")
        compose.tap("save")
        compose.awaitText("sync-growth-0", syncLabel(SyncState.CONFLICT))
        compose.tap("open-conflicts")
        compose.awaitText("conflict-text", "메모가 두 기기에서 다르게 바뀌었어요. 다른 기기에는 메모가 비어 있어요.")
        compose.awaitConflict(mine = note("메모 없음"), theirs = note(EMPTY_VALUE))
        compose.awaitTag("conflict-theirs-empty")
        assertNoTag("conflict-mine-empty")
        compose.settleConflict("keep-mine")
        compose.awaitGone("sync-growth-0")
        assertEquals("메모 없음", serverRow("growth_records", NOTE).getString("memo"))
    }

    @Test
    fun aRecordDeletedElsewhereIsDeletedHereOnlyAfterASecondQuestion() {
        signInAndOpenThePlant()
        compose.awaitText("growth-0", "흙 마름")
        changeElsewhere("growth_records", NOTE, "deleted_at", "2027-01-12T00:10:00+00:00")
        compose.tap("growth-0")
        compose.type("growth-memo", "물 300ml")
        compose.tap("save")
        compose.awaitTag("open-conflicts")
        compose.awaitText("growth-0", "물 300ml")
        val sent = writes.size

        // The question says what is lost; 다시 비교하기 and the system's back leave both sides as they are.
        compose.tap("open-conflicts")
        compose.awaitText("conflict-title", "다른 기기에서 기록을 지웠어요")
        compose.awaitConflict(mine = note("물 300ml"), theirs = listOf("성장 기록", "삭제됨"))
        compose.settleConflict("deletion-delete")
        compose.awaitText("deletion-question", "이 기록과 연결된 사진이 모든 기기에서 지워져요.")
        compose.tap("dismiss-deletion")
        compose.awaitGone("deletion-question")
        compose.tap("conflict-apply")
        compose.awaitTag("deletion-question")
        compose.systemBack()
        compose.awaitGone("deletion-question")

        // The pick is kept when the screen turns, and still nothing is deleted or sent.
        scenario!!.recreate()
        compose.awaitTag("deletion-delete")
        compose.node("deletion-delete").assertIsSelected()
        compose.tap("back")
        compose.awaitText("growth-0", "물 300ml")
        assertEquals("nothing is sent before the pick", sent, writes.size)

        // Bringing it back sends the text of this device with the same id.
        compose.tap("open-conflicts")
        compose.settleConflict("deletion-keep")
        compose.awaitText("detail-name", "몬스테라")
        compose.awaitGone("open-conflicts")
        compose.awaitText("growth-0", "물 300ml")
        compose.waitUntil(10_000) { serverRow("growth_records", NOTE).let { it.isNull("deleted_at") && it.getString("memo") == "물 300ml" } }

        // Deleted elsewhere once more: this time the user keeps it deleted, and only the note goes.
        changeElsewhere("growth_records", NOTE, "deleted_at", "2027-01-12T00:20:00+00:00")
        compose.awaitGone("sync-growth-0")
        compose.tap("growth-0")
        compose.type("growth-memo", "물 400ml")
        compose.tap("save")
        compose.tap("open-conflicts")
        compose.settleByDeleting()
        compose.awaitText("detail-name", "몬스테라")
        compose.awaitGone("growth-0")
        compose.awaitText("detail-interval", "7일마다")
    }

    @Test
    fun aPlantDeletedHereAndChangedElsewhereWaitsForThePickOnBothSides() {
        signInAndOpenThePlant()
        compose.awaitText("growth-0", "흙 마름")
        changeElsewhere("plants", PLANT, "name", "몬스테라 큰 화분")
        fun deleteThePlant(id: Int) {
            compose.tapInPlantMenu("delete-plant")
            compose.tap("confirm-delete-plant")
            compose.awaitTag("held-delete-$id")
        }
        deleteThePlant(1)
        assertTrue("the server keeps it", serverRow("plants", PLANT).isNull("deleted_at"))

        // 삭제 취소 brings back the plant as the other device has it, with its records. It is stored anew, as plant 2.
        compose.tap("held-delete-1")
        compose.awaitText("conflict-title", "다른 기기에서 식물을 바꿨어요")
        compose.awaitConflict(mine = listOf("식물", "삭제 대기"), theirs = listOf("식물", "몬스테라 큰 화분", "기록", "2건"))
        compose.settleConflict("deletion-keep")
        compose.awaitGone("held-delete-1")
        compose.openPlant(2)
        compose.awaitText("detail-name", "몬스테라 큰 화분")
        compose.awaitText("growth-0", "흙 마름")
        compose.awaitText("detail-interval", "7일마다")

        // Deleted again after another change there: 그래도 삭제 asks with the plant's name, then deletes it everywhere.
        changeElsewhere("plants", PLANT, "name", "몬스테라 왕")
        deleteThePlant(2)
        compose.tap("held-delete-2")
        compose.settleConflict("deletion-delete")
        compose.awaitText("deletion-question", "모든 기기에서 지워져요.")
        assertTrue("the server keeps it until the user says yes", serverRow("plants", PLANT).isNull("deleted_at"))
        compose.tap("confirm-deletion")
        compose.awaitTag("plants-empty")
        compose.awaitGone("held-delete-2")
        compose.waitUntil(10_000) { !serverRow("plants", PLANT).isNull("deleted_at") }
    }

    @Test
    fun todayLeadsToTheRecordsThatWaitAndBackOnceTheyArePicked() {
        signInAndOpenThePlant()
        compose.awaitText("growth-0", "흙 마름")
        changeElsewhere("growth_records", NOTE, "memo", "물 500ml")
        compose.tap("growth-0")
        compose.type("growth-memo", "물 300ml")
        compose.tap("save")
        compose.awaitTag("open-conflicts")

        compose.openTab(Tab.TODAY)
        compose.awaitText("today-conflicts", "몬스테라의 기록이 다른 기기에서도 바뀌었어요.")
        compose.tap("today-open-conflicts")
        compose.awaitConflict(mine = note("물 300ml"), theirs = note("물 500ml"))
        compose.settleConflict("take-theirs")
        compose.awaitTag("today-date")
        compose.awaitGone("today-conflicts")
    }

    @Test
    fun aPickThatCannotBeSavedSaysSoInSightAndCanBeMadeAgain() = onSmallScreen {
        signInAndOpenThePlant()
        compose.awaitText("growth-0", "흙 마름")
        changeElsewhere("plants", PLANT, "name", "몬스테라 큰 화분")
        changeElsewhere("growth_records", NOTE, "memo", "물 500ml")
        compose.tap("growth-0")
        compose.type("growth-memo", "물 300ml")
        compose.tap("save")
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-location", "베란다")
        compose.tap("save")
        compose.awaitText("open-conflicts", "기록 2건 비교하기")

        // The second of two conflicts, its choices far below what the page says.
        compose.tap("open-conflicts")
        compose.awaitText("conflict-count", "확인할 기록 2건")
        compose.tap("conflict-1")
        compose.awaitText("conflict-text", "이름, 장소가 두 기기에서 다르게 바뀌었어요.")
        whileWritesFail("plants", "growth_records") {
            compose.settleConflict("take-theirs")
            compose.awaitWhole("conflict-message")
        }
        compose.tap("conflict-apply") // the pick is still there
        compose.awaitText("conflict-text", "메모가 두 기기에서 다르게 바뀌었어요.")
        compose.awaitGone("conflict-count")
        compose.settleConflict("take-theirs")
        compose.awaitText("detail-name", "몬스테라 큰 화분")
        compose.awaitText("growth-0", "물 500ml")
    }

    @Test
    fun aRecordDeletedHereAndChangedElsewhereWaitsForThePick() {
        wateredTwiceToday()
        signInAndOpenThePlant()
        fun changeItElsewhereAndDeleteItHere(at: String) {
            changeElsewhere("care_events", WATERED_B, "corrected_at", at)
            compose.tap("open-repeated-watering")
            compose.tap("delete-repeat-0")
            compose.tap("confirm-delete-repeat")
            compose.awaitGone("same-day-0")
            compose.tap("back")
            compose.tap("open-conflicts")
            compose.awaitText("conflict-title", "다른 기기에서 기록을 바꿨어요")
            compose.awaitConflict(
                mine = listOf("물주기 기록", "삭제 대기"),
                theirs = listOf("날짜", "1월 12일 (화)", "기록", "물 줌", "상태", "바뀜"),
            )
        }

        // 삭제 취소 brings the record back here as the other device has it, and sends nothing.
        changeItElsewhereAndDeleteItHere("2027-01-12T00:10:00+00:00")
        val sent = writes.size
        compose.settleConflict("deletion-keep")
        compose.awaitGone("open-conflicts")
        compose.awaitTag("open-repeated-watering") // both completions are there again
        assertEquals(sent, writes.size)
        assertTrue("the server keeps it", serverRow("care_events", WATERED_B).isNull("deleted_at"))

        // 그래도 삭제 asks first; the server loses the record only after the yes, and only that one.
        changeItElsewhereAndDeleteItHere("2027-01-12T00:20:00+00:00")
        compose.settleConflict("deletion-delete")
        compose.awaitText("deletion-question", "이 물주기 기록이 모든 기기에서 지워져요.")
        assertTrue("the server keeps it until the user says yes", serverRow("care_events", WATERED_B).isNull("deleted_at"))
        compose.tap("confirm-deletion")
        compose.awaitGone("open-conflicts")
        compose.waitUntil(10_000) { !serverRow("care_events", WATERED_B).isNull("deleted_at") }
        assertTrue("the other one stays", serverRow("care_events", WATERED_A).isNull("deleted_at"))
        compose.awaitText("detail-next-due", "1월 19일")
        assertNoTag("open-repeated-watering")
    }

    @Test
    fun twoCompletionsOfOneDayShowTheNoticeAndOneIsDeletedHereAndOnTheServer() {
        wateredTwiceToday()
        signInAndOpenThePlant()
        assertNoTag("open-conflicts")
        compose.openHistory()
        compose.awaitTag("history-1")
        compose.awaitText("same-day-0", "1월 12일에 물주기 완료가 2건 기록됐어요.")

        // The question names the later one; 기록 남기기 changes nothing.
        compose.tap("delete-repeat-0")
        compose.awaitText("delete-repeat-question", "1월 12일 오전 8시 5분에 남긴 물주기 완료 1건을 지워요.")
        compose.tap("dismiss-delete-repeat")
        compose.awaitGone("delete-repeat-question")
        compose.awaitTag("same-day-0")
        assertTrue(writes.isEmpty())

        compose.tap("delete-repeat-0")
        compose.tap("confirm-delete-repeat")
        compose.awaitGone("same-day-0")
        compose.tap("history-kind-watering")
        assertNoTag("history-1")
        compose.onNodeWithTag("history-0").assertTextEquals("1월 12일 (화)", "물 줌", "다음 물주기는 1월 19일 (화)")
        compose.waitUntil(10_000) { writes.isNotEmpty() }
        val (_, request) = writes.single()
        assertEquals(listOf("delete", "care_events", WATERED_B, "1"), listOf(
            request.getString("op"), request.getString("table_name"), request.getJSONObject("row_data").getString("id"),
            request.get("base_version").toString(),
        ))
        assertTrue("deleted on the server", !serverRow("care_events", WATERED_B).isNull("deleted_at"))
        assertTrue("the other one stays", serverRow("care_events", WATERED_A).isNull("deleted_at"))
        compose.tap("back")
        compose.awaitText("detail-next-due", "1월 19일")
    }
}
