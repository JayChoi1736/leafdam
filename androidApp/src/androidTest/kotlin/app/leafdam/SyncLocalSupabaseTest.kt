package app.leafdam

import android.net.ConnectivityManager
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
import app.leafdam.data.AccountPartitions
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.data.SyncState
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import okhttp3.Interceptor
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The change queue end to end against the local Supabase (docs/sync-push.md), on the emulator in
 * real airplane mode: a watering completed and corrected and a plant renamed while offline stay on
 * the device as "동기화 대기" through a restart, and go to the server once each when the
 * connection is back (SYNC-01). Then an answer lost on the way back (SYNC-03a): the server wrote
 * the change, the app shows "동기화 실패", resends the same request after the wait, and the server
 * writes nothing twice. Needs server settings in the build; scripts/e2e_local.sh provides them and
 * fails on a skip.
 */
class SyncLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine

    /** Every sync_write request body that reached the server, in order. */
    private val sent = CopyOnWriteArrayList<String>()

    /** The next sync_write reaches the server, which writes it, but its answer never reaches the app. */
    @Volatile
    private var loseNextAnswer = false

    private val recordingEngine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                if (!request.url.encodedPath.endsWith("/rpc/sync_write")) return@Interceptor chain.proceed(request)
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                val response = chain.proceed(request) // throws when the server cannot be reached: nothing to record
                sent += body
                if (loseNextAnswer) {
                    loseNextAnswer = false
                    response.close()
                    throw IOException("answer lost on the way back")
                }
                response
            },
        )
    }

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        airplaneMode(false)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = recordingEngine
    }

    @After
    fun cleanUp() {
        airplaneMode(false)
        scenario?.close()
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).let { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
        }

    /** Real airplane mode on the emulator; waits until the system reports the network gone or back. */
    private fun airplaneMode(on: Boolean) {
        shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val deadline = System.currentTimeMillis() + 60_000
        while ((connectivity.activeNetwork != null) == on && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertEquals("airplane mode ${if (on) "on" else "off"}", !on, connectivity.activeNetwork != null)
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        launch()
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

    // Labels inside a card are merged into the card's node, so they are looked up in the unmerged tree.
    private fun awaitTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitNoTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun textsOf(tag: String): List<String?> =
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("")
        }

    /** Waits for [tag] to read [expected]; on timeout says what it read instead. */
    private fun awaitText(tag: String, expected: String, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { expected in textsOf(tag) }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${textsOf(tag)}", e)
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun sentTables() = sent.map { JSONObject(it).getString("table_name") }

    @Test
    fun changesMadeInAirplaneModeGoToTheServerOnceWhenTheConnectionIsBack() {
        val email = "sync-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        launch()
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        val token = LocalSupabase.accessToken(email, password)
        val userId = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userId) }

        // Online: a plant with a schedule due today reaches the server right away.
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "7")
        type("schedule-next-in", "0")
        tap("save")
        awaitTag("detail-next-due")
        awaitNoTag("sync-schedule")
        awaitNoTag("sync-detail-plant")
        assertEquals(1, LocalSupabase.ownRows(token).getJSONArray("plants").length())
        tap("back")

        // Airplane mode: complete the watering, correct it to skipped, rename the plant.
        airplaneMode(true)
        tap("done-1")
        awaitTag("today-empty")
        tap("plant-item-1")
        awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        tap("edit-event")
        tap("choose-skipped")
        tap("confirm")
        awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        tap("edit-plant")
        type("plant-name", "몬스테라 큰 화분")
        tap("save")
        awaitText("sync-detail-plant", syncLabel(SyncState.WAITING))
        awaitText("sync-schedule", syncLabel(SyncState.WAITING))
        val sentOnline = sent.size

        // Still offline after the app is closed and opened again: the records and their state are kept.
        restart()
        awaitText("sync-plant-1", syncLabel(SyncState.WAITING))
        tap("plant-item-1")
        awaitText("sync-history-0", syncLabel(SyncState.WAITING))
        assertEquals("nothing reached the server without a connection", sentOnline, sent.size)

        // The connection is back: each changed row goes once, and the lines go away.
        airplaneMode(false)
        awaitNoTag("sync-history-0", 60_000)
        awaitNoTag("sync-detail-plant", 60_000)
        awaitNoTag("sync-schedule", 60_000)
        // Sent in the order the changes were made; the correction joined the completion it changed.
        assertEquals(listOf("plants", "watering_schedules", "care_events", "watering_schedules", "plants"), sentTables())
        assertEquals("one request per change, never repeated", sent.size, sent.map { JSONObject(it).getString("request_id") }.toSet().size)

        val rows = LocalSupabase.ownRows(token)
        val plant = rows.getJSONArray("plants").objects().single()
        assertEquals("몬스테라 큰 화분", plant.getString("name"))
        assertEquals(2, plant.getInt("server_version"))
        val event = rows.getJSONArray("care_events").objects().single()
        assertEquals("one watering on the server, as it is now", "skipped", event.getString("kind"))
        assertEquals(plant.getString("id"), event.getString("plant_id"))
        assertEquals(1, event.getInt("server_version"))
        val schedule = rows.getJSONArray("watering_schedules").objects().single()
        val local = runBlocking { WateringScheduleRepository(LeafdamEnvironment.database(context)).scheduleFor(1) }!!
        assertEquals(LocalDate.fromEpochDays(local.nextDueEpochDay).toString(), schedule.getString("next_due_on"))

        // SYNC-03a: the server writes the rename but the answer is lost; the app retries the same request after its wait.
        loseNextAnswer = true
        val before = sent.size
        tap("edit-plant")
        type("plant-name", "몬스테라 창가")
        tap("save")
        awaitText("sync-detail-plant", syncLabel(SyncState.FAILED))
        assertEquals("몬스테라 창가", LocalSupabase.ownRows(token).getJSONArray("plants").objects().single().getString("name"))
        awaitNoTag("sync-detail-plant", 60_000)
        assertEquals("the resend is the same request_id and body", listOf(sent[before], sent[before]), sent.drop(before))
        val renamed = LocalSupabase.ownRows(token).getJSONArray("plants").objects().single()
        assertEquals("written once: version 3, not 4", 3, renamed.getInt("server_version"))
        assertEquals(1, LocalSupabase.ownRows(token).getJSONArray("care_events").length())
        assertTrue(sent.all { JSONObject(it).getJSONObject("row_data").getString("user_id") == userId })
    }
}
