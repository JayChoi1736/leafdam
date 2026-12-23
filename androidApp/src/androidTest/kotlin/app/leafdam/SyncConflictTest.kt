package app.leafdam

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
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
 * device's own value marked 충돌 and a way to the conflict screen, which compares both values; the
 * other value replaces this one with nothing sent, this device's value goes out on the server's
 * version. CF-4: two completions of one day show "같은 날 두 번 기록됨", and "하나 지우기" deletes the
 * later one here and on the server after a question.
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

    private fun tap(tag: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        awaitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun texts(tag: String, merged: Boolean = false): List<String> =
        compose.onAllNodesWithTag(tag, useUnmergedTree = !merged).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
        }

    private fun awaitTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitNoTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun assertNoTag(tag: String) {
        assertEquals(tag, 0, compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** Waits for [tag] to read [expected] (a card's texts merged); on timeout says what it read. */
    private fun awaitText(tag: String, expected: String, merged: Boolean = false) {
        try {
            compose.waitUntil(10_000) { texts(tag, merged).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag, merged)}", e)
        }
    }

    private fun signInAndOpenThePlant() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitTag("plants-empty")
        tap("open-account")
        type("account-email-input", EMAIL_A)
        type("account-password", "local-only-pw")
        tap("sign-in")
        awaitText("account-summary", "로그인: $EMAIL_A")
        awaitText("plant-item-1", "몬스테라", merged = true)
        tap("plant-item-1")
        awaitText("detail-name", "몬스테라")
    }

    @Synchronized
    private fun serverRow(table: String, id: String): JSONObject = JSONObject(rows.getValue(table to id).toString())

    @Test
    fun aChangeThatMetANewerOneShowsBothValuesAndThePickEndsTheSameOnTheServer() {
        signInAndOpenThePlant()
        awaitText("growth-0", "흙 마름", merged = true)
        assertNoTag("open-conflicts")

        // Another device changes the note first; this device, which has not read it, changes it too (SYNC-06).
        changeElsewhere("growth_records", NOTE, "memo", "물 500ml")
        tap("growth-0")
        type("growth-memo", "물 300ml")
        tap("save")

        // The later device keeps its value, marked 충돌, with the way to pick.
        awaitText("sync-growth-0", "다른 기기에서 바뀐 기록은 보내지 않았어요.")
        awaitText("growth-0", "물 300ml", merged = true)
        awaitText("open-conflicts", "동기화 충돌 해결 (1건)", merged = true)
        assertEquals("물 500ml", serverRow("growth_records", NOTE).getString("memo"))
        val sent = writes.size

        // The conflict screen shows both whole values; the user takes the other device's.
        tap("open-conflicts")
        awaitText("conflict-mine-0", "이 기기: 2027-01-10 · 물 300ml")
        awaitText("conflict-theirs-0", "다른 기기: 2027-01-10 · 물 500ml")
        tap("take-theirs-0")
        awaitText("detail-name", "몬스테라")
        awaitText("growth-0", "물 500ml", merged = true)
        awaitNoTag("sync-growth-0")
        assertNoTag("open-conflicts")
        Thread.sleep(500)
        assertEquals("taking the other value sends nothing", sent, writes.size)

        // The plant this time: other fields changed (name there, location here), and the user keeps this device's.
        changeElsewhere("plants", PLANT, "name", "몬스테라 큰 화분")
        tap("edit-plant")
        type("plant-location", "베란다")
        tap("save")
        awaitText("sync-detail-plant", "다른 기기에서 바뀐 기록은 보내지 않았어요.")
        awaitText("detail-location", "장소: 베란다")
        awaitText("detail-name", "몬스테라")
        tap("open-conflicts")
        awaitText("conflict-mine-0", "이 기기: 몬스테라, 베란다")
        awaitText("conflict-theirs-0", "다른 기기: 몬스테라 큰 화분, 거실")
        val firstTry = writes.last().first
        tap("keep-mine-0")
        awaitText("detail-location", "장소: 베란다")
        awaitNoTag("sync-detail-plant")
        assertNoTag("open-conflicts")
        val (requestId, request) = writes.last()
        assertNotEquals("the pick goes out as a new change", firstTry, requestId)
        assertEquals(2L, request.getLong("base_version"))
        val plant = serverRow("plants", PLANT)
        assertEquals(listOf("몬스테라", "베란다", "3"), listOf(plant.getString("name"), plant.getString("location"), plant.get("server_version").toString()))
    }

    @Test
    fun twoCompletionsOfOneDayShowTheNoticeAndOneIsDeletedHereAndOnTheServer() {
        fun watered(id: String, at: String) = JSONObject().put("id", id).put("plant_id", PLANT).put("request_id", id).put("kind", "completed")
            .put("occurred_at", at).put("recorded_on", "2027-01-12").put("recorded_zone_id", "Asia/Seoul")
            .put("closed_due_on", "2027-01-12").put("due_after_on", "2027-01-19").put("canceled_at", JSONObject.NULL)
            .put("corrected_at", JSONObject.NULL).put("server_version", 1)
        // Two devices completed today's watering offline, at 08:00 and 08:05 in Seoul (SYNC-05).
        put("care_events", watered(WATERED_A, "2027-01-11T23:00:00+00:00"))
        put("care_events", watered(WATERED_B, "2027-01-11T23:05:00+00:00"))
        signInAndOpenThePlant()
        awaitTag("history-1")
        awaitText("same-day-0", "같은 날 두 번 기록됨 · 2027-01-12 완료 2건")
        assertNoTag("open-conflicts")

        // The question names the later one; 그만두기 changes nothing.
        tap("delete-repeat-0")
        awaitText("delete-repeat-question", "2027-01-12 08:05에 기록한 완료 1건을 지울까요?")
        tap("dismiss-delete-repeat")
        awaitTag("delete-repeat-0")
        assertTrue(writes.isEmpty())

        tap("delete-repeat-0")
        tap("confirm-delete-repeat")
        awaitNoTag("same-day-0")
        assertNoTag("history-1")
        awaitText("history-0", "2027-01-12 · 완료")
        compose.waitUntil(10_000) { writes.isNotEmpty() }
        val (_, request) = writes.single()
        assertEquals(listOf("delete", "care_events", WATERED_B, "1"), listOf(
            request.getString("op"), request.getString("table_name"), request.getJSONObject("row_data").getString("id"),
            request.get("base_version").toString(),
        ))
        assertTrue("deleted on the server", !serverRow("care_events", WATERED_B).isNull("deleted_at"))
        assertTrue("the other one stays", serverRow("care_events", WATERED_A).isNull("deleted_at"))
        awaitText("detail-next-due", "2027-01-19")
    }
}
