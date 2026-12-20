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
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER_A = "11111111-1111-1111-1111-111111111111"
private const val EMAIL_A = "a@leafdam.test"
private const val PLANT = "aaaaaaaa-0000-4000-8000-000000000001"
private const val EVENT = "bbbbbbbb-0000-4000-8000-000000000002"
private const val RECORD = "dddddddd-0000-4000-8000-000000000004"

/**
 * The real activity and Room file pulling an account's rows from a fake server
 * (docs/sync-pull.md): on a fresh install, signing in brings the plant, its schedule, watering
 * history and growth note onto the screens with no sync line under them, and nothing goes back to
 * the server. Another device's change shows after a new connection, a deletion after the app comes
 * back to the screen, and nothing is read in between.
 */
class SyncPullTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val online = MutableStateFlow(true)
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val savedOnline = LeafdamEnvironment.online

    /** The plant as the server keeps it; the test changes it as another device would. */
    @Volatile
    private var plantName = "몬스테라"

    @Volatile
    private var plantVersion = 1

    @Volatile
    private var plantDeletedAt: String? = null

    private val reads = AtomicInteger()
    private val writes = CopyOnWriteArrayList<String>()

    private fun jwt(userId: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"$userId","role":"authenticated"}""".toByteArray())
        return "$header.$payload.c2ln"
    }

    /**
     * USER_A's rows as rpc/read_own_rows gives them: 몬스테라 watered on 2027-01-05 every 7 days, so
     * due on 2027-01-12 (today in the test clock), and a growth note.
     */
    private fun ownRows(): String {
        val deletedAt = plantDeletedAt?.let { "\"$it\"" } ?: "null"
        return """{
            "plants": [{"id": "$PLANT", "user_id": "$USER_A", "name": "$plantName", "location": "거실",
                        "server_version": $plantVersion, "deleted_at": $deletedAt}],
            "watering_schedules": [{"id": "$PLANT", "user_id": "$USER_A", "plant_id": "$PLANT", "interval_days": 7,
                                    "next_due_on": "2027-01-12", "server_version": 1, "deleted_at": null}],
            "care_events": [{"id": "$EVENT", "user_id": "$USER_A", "plant_id": "$PLANT", "request_id": "$EVENT",
                             "kind": "completed", "occurred_at": "2027-01-05T01:00:00+00:00", "recorded_on": "2027-01-05",
                             "recorded_zone_id": "Asia/Seoul", "closed_due_on": "2027-01-05", "due_after_on": "2027-01-12",
                             "canceled_at": null, "corrected_at": null, "server_version": 1, "deleted_at": null}],
            "growth_records": [{"id": "$RECORD", "user_id": "$USER_A", "plant_id": "$PLANT", "record_date": "2027-01-10",
                                "memo": "새 잎이 났어요", "client_created_at": "2027-01-10T01:00:00+00:00",
                                "client_updated_at": null, "server_version": 1, "deleted_at": null}],
            "growth_photos": []
        }"""
    }

    private val fakeServer = MockEngine { request ->
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        when {
            request.url.encodedPath.endsWith("/token") -> respond(
                """{"access_token":"${jwt(USER_A)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh-a",""" +
                    """"user":{"id":"$USER_A","aud":"authenticated","role":"authenticated","email":"$EMAIL_A"}}""",
                HttpStatusCode.OK,
                json,
            )
            request.url.encodedPath.endsWith("/rpc/read_own_rows") -> {
                reads.incrementAndGet()
                respond(ownRows(), HttpStatusCode.OK, json)
            }
            request.url.encodedPath.endsWith("/rpc/sync_write") -> {
                writes += request.url.encodedPath
                respond("""{"message":"not expected"}""", HttpStatusCode.InternalServerError, json)
            }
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
        // 2027-01-12 08:00 in Seoul: the restored schedule is due today.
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

    @Test
    fun signingInOnAFreshInstallRestoresTheAccountAndLaterChangesComeOnEntryAndReconnection() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitTag("plants-empty")
        tap("open-account")
        type("account-email-input", EMAIL_A)
        type("account-password", "local-only-pw")
        tap("sign-in")
        awaitText("account-summary", "로그인: $EMAIL_A")

        // Home: the restored plant, due today, with no sync line (nothing waits to be sent).
        awaitText("plant-item-1", "몬스테라", merged = true)
        awaitText("plant-item-1", "장소: 거실", merged = true)
        awaitTag("today-item-1")
        assertNoTag("sync-plant-1")
        tap("plant-item-1")
        awaitText("detail-name", "몬스테라")
        awaitText("detail-interval", "주기: 7일마다")
        awaitTag("history-0")
        assertNoTag("history-1")
        awaitText("growth-0", "새 잎이 났어요", merged = true)
        listOf("sync-detail-plant", "sync-schedule", "sync-history-0", "sync-growth-0").forEach(::assertNoTag)
        assertEquals("read once, on sign-in", 1, reads.get())
        assertTrue("restoring sends nothing back", writes.isEmpty())

        // Another device renames it. Nothing is polled; a new connection reads it and the open screen shows it.
        plantName = "몬스테라 큰 화분"
        plantVersion = 2
        Thread.sleep(1_500)
        assertEquals(1, reads.get())
        awaitText("detail-name", "몬스테라")
        online.value = false
        compose.waitForIdle()
        Thread.sleep(500)
        online.value = true
        awaitText("detail-name", "몬스테라 큰 화분")
        assertEquals(2, reads.get())

        // Another device deletes it. The app reads again when it comes back to the screen, and the plant is gone.
        tap("back")
        awaitText("plant-item-1", "몬스테라 큰 화분", merged = true)
        scenario!!.moveToState(Lifecycle.State.CREATED)
        plantDeletedAt = "2027-01-12T00:00:00+00:00"
        plantVersion = 3
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        awaitTag("plants-empty")
        awaitTag("today-empty")
        assertNoTag("plant-item-1")
        assertEquals(3, reads.get())
        assertTrue(writes.isEmpty())
    }
}
