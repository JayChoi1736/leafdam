package app.leafdam

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.SyncState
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
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER_A = "11111111-1111-1111-1111-111111111111"
private const val EMAIL_A = "a@leafdam.test"

/**
 * The real activity, Room file and change queue against a fake account server (docs/sync-push.md):
 * records saved without a connection say "동기화 대기" under them, a refused send says
 * "동기화 실패", and the lines go away once a new connection sends everything. Airplane mode is
 * simulated by [online] (what the system reports) while the fake server stays reachable, so only
 * the app's own rule keeps requests from going out.
 */
class SyncStatusTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val online = MutableStateFlow(false)
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedOnline = LeafdamEnvironment.online

    /** Every sync_write that reached the fake server: (request_id, table_name, row_data). */
    private val writes = CopyOnWriteArrayList<Triple<String, String, JSONObject>>()

    @Volatile
    private var serverDown = false

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /** Password sign-in for a@, and sync_write that applies every request once (a resend gets the same answer). */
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
            request.url.encodedPath.endsWith("/rpc/sync_write") -> {
                if (serverDown) {
                    respond("""{"message":"unavailable"}""", HttpStatusCode.ServiceUnavailable, json)
                } else {
                    val call = JSONObject(body)
                    val row = call.getJSONObject("row_data")
                    val requestId = call.getString("request_id")
                    if (writes.none { it.first == requestId }) writes += Triple(requestId, call.getString("table_name"), row)
                    val version = writes.count { it.second == call.getString("table_name") && it.third.getString("id") == row.getString("id") }
                    respond("""{"status":"applied","server_version":$version,"row":$row}""", HttpStatusCode.OK, json)
                }
            }
            request.url.encodedPath.endsWith("/rpc/read_own_rows") -> respond(
                """{"plants":[],"watering_schedules":[],"care_events":[],"growth_records":[],"growth_photos":[]}""",
                HttpStatusCode.OK,
                json,
            )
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
        // 2027-01-12 08:00 in Seoul.
        LeafdamEnvironment.clock = AppClock({ Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() }, { TimeZone.of("Asia/Seoul") })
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

    private fun tables() = writes.map { it.second }

    @Test
    fun offlineRecordsSayWaitingAFailedSendSaysFailedAndANewConnectionSendsThemOnce() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(EMAIL_A, "local-only-pw", USER_A)

        // Airplane mode: add a plant, give it a schedule due today, water it and correct that to skipped.
        compose.addPlant("몬스테라")
        compose.awaitText("sync-plant-1", syncLabel(SyncState.WAITING))
        compose.setWatering(1, 7, LocalDate.parse("2027-01-12").toEpochDays())
        compose.awaitText("sync-schedule", syncLabel(SyncState.WAITING))
        compose.onNodeWithTag("sync-detail-plant").assertExists()
        compose.openTab(Tab.TODAY)
        compose.tap("done-1")
        compose.awaitTag("today-empty")
        compose.openPlant(1)
        compose.openHistory()
        compose.awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        compose.tap("edit-event")
        compose.tap("choose-skipped")
        compose.tap("confirm")
        compose.awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        assertEquals("nothing goes out without a connection", emptyList<String>(), tables())

        // The connection is back: everything goes out once and the lines go away.
        online.value = true
        compose.awaitGone("sync-history-0")
        compose.tap("back")
        compose.awaitTag("detail-name")
        compose.awaitGone("sync-schedule")
        compose.awaitGone("sync-detail-plant")
        assertEquals(listOf("plants", "watering_schedules", "care_events"), tables())
        assertEquals("skipped", writes.single { it.second == "care_events" }.third.getString("kind"))

        // The server fails: the change stays on the device and says so.
        serverDown = true
        compose.tapInPlantMenu("edit-plant")
        compose.type("plant-name", "몬스테라 큰 화분")
        compose.tap("save")
        compose.awaitText("detail-name", "몬스테라 큰 화분")
        compose.awaitText("sync-detail-plant", syncLabel(SyncState.FAILED))

        // Airplane mode on and off again: the new connection sends it at once, without waiting for the retry time.
        serverDown = false
        online.value = false
        compose.waitForIdle()
        Thread.sleep(1_000) // the app sees the drop before the connection comes back
        online.value = true
        compose.awaitGone("sync-detail-plant")
        assertEquals(listOf("plants", "watering_schedules", "care_events", "plants"), tables())
        assertEquals("몬스테라 큰 화분", writes.last().third.getString("name"))
        assertEquals("the same plant", writes.first().third.getString("id"), writes.last().third.getString("id"))
        compose.tap("back")
        compose.awaitTag("plant-item-1")
        compose.awaitGone("sync-plant-1")
    }
}
