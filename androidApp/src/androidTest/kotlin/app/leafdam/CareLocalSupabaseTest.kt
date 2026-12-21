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
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.CareRepository
import app.leafdam.data.CareType
import app.leafdam.data.ChangeQueue
import app.leafdam.data.EditResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.buildLeafdamDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Fertilizing and repotting between two devices of one account on the local Supabase
 * (docs/care-schedules.md). Device X is the app on the emulator; device Y is a second client inside
 * the test with its own Room file and session. X's schedules and completion reach the server's new
 * tables and Y; Y's cancel and Y's plant deletion (which carries the care rows as `children`) reach
 * the server and X; another account reads none of it. Needs server settings in the build;
 * scripts/e2e_local.sh provides them and fails on a skip.
 */
class CareLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("care-e2e-device-y.db")
    private var device: Device? = null

    private class MemorySecrets : SecretStore {
        private val values = ConcurrentHashMap<String, String>()

        override suspend fun read(name: String): String? = values[name]

        override suspend fun write(name: String, value: String) {
            values[name] = value
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    /** Another device of the account: its own Room file, session and change queue. */
    private inner class Device(file: File) {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, file.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-${file.nameWithoutExtension}").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        fun close() {
            db.close()
            runBlocking { accounts.close() }
            home.deleteRecursively()
        }
    }

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        airplaneMode(false)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = null
    }

    @After
    fun cleanUp() {
        airplaneMode(false)
        scenario?.close()
        device?.close()
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        context.deleteDatabase(deviceFile.absolutePath)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).let { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
        }

    private fun airplaneMode(on: Boolean) {
        shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val deadline = System.currentTimeMillis() + 60_000
        while ((connectivity.activeNetwork != null) == on && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertEquals("airplane mode ${if (on) "on" else "off"}", !on, connectivity.activeNetwork != null)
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

    private fun awaitTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitNoTag(tag: String, timeout: Long = 20_000) {
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun texts(tag: String, merged: Boolean): List<String> =
        compose.onAllNodesWithTag(tag, useUnmergedTree = !merged).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" | ").orEmpty()
        }

    private fun awaitText(tag: String, expected: String, merged: Boolean = false, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { texts(tag, merged).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag, merged)}", e)
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun JSONObject.live(table: String): List<JSONObject> = getJSONArray(table).objects().filter { it.isNull("deleted_at") }

    private fun userIdOf(token: String): String =
        JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        return Triple(email, token, userIdOf(token))
    }

    private fun setCare(type: String, interval: String, nextIn: String) {
        tap("edit-care-$type")
        type("schedule-interval", interval)
        type("schedule-next-in", nextIn)
        tap("save")
        awaitText("detail-care-$type", "${interval}일마다")
    }

    @Test
    fun fertilizingAndRepottingGoBetweenTwoDevicesAndLeaveWithThePlant() {
        val (email, token, userA) = newAccount("care-a")

        // Device X, the app: a plant with both schedules; the fertilizing due today is done from today's list.
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userA) }
        tap("add-plant")
        type("plant-name", "몬스테라")
        tap("save")
        tap("plant-item-1")
        setCare("fertilizing", "30", "0")
        setCare("repotting", "365", "5")
        tap("back")
        tap("care-done-fertilizing-1")
        awaitText("action-message", "비료 완료로 기록했어요")
        awaitNoTag("today-care-fertilizing-1")
        tap("plant-item-1")
        awaitText("care-history-0", "비료 완료")
        listOf("sync-detail-plant", "sync-care-schedule-fertilizing", "sync-care-schedule-repotting", "sync-care-history-0")
            .forEach { awaitNoTag(it, 60_000) }

        // The server has one row in each new table; both schedules share the plant's id, as watering's does.
        val server = LocalSupabase.ownRows(token)
        val plantId = server.live("plants").single().getString("id")
        val fertilizing = server.live("fertilizing_schedules").single()
        val repotting = server.live("repotting_schedules").single()
        val done = server.live("care_completions").single()
        assertEquals(listOf(plantId, plantId), listOf(fertilizing.getString("id"), repotting.getString("id")))
        assertEquals(listOf(30, 365), listOf(fertilizing.getInt("interval_days"), repotting.getInt("interval_days")))
        val today = LocalDate.parse(done.getString("recorded_on"))
        assertEquals("fertilizing", done.getString("care_type"))
        assertEquals(today.toString(), done.getString("closed_due_on"))
        assertEquals(LocalDate.fromEpochDays(today.toEpochDays() + 30).toString(), done.getString("due_after_on"))
        assertEquals(done.getString("due_after_on"), fertilizing.getString("next_due_on"))
        assertTrue("not canceled", done.isNull("canceled_at"))

        // Device Y: an empty device signs in as A and gets the plant, both schedules and the completion.
        val y = Device(deviceFile).also { device = it }
        runBlocking {
            y.signIn(email, userA)
            assertEquals(PullResult(written = 4, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userA))
            val plant = PlantRepository(y.db).getAll().single()
            val care = CareRepository(y.db)
            assertEquals(
                listOf(CareType.FERTILIZING to fertilizing.getString("next_due_on"), CareType.REPOTTING to repotting.getString("next_due_on")),
                care.schedules().map { it.type to LocalDate.fromEpochDays(it.nextDueEpochDay).toString() },
            )
            val completion = care.historyFor(plant.id).single()
            assertEquals(today.toEpochDays(), completion.recordedDate.epochDay)
            assertEquals(0, y.queue.count(userA))

            // Y takes the completion back: the server keeps the row as canceled and reopens today's fertilizing.
            assertEquals(EditResult.Done(today.toEpochDays()), care.cancel(completion.id, System.currentTimeMillis()))
            assertEquals(0, y.queue.send(userA))
        }
        val canceled = LocalSupabase.ownRows(token)
        assertFalse("canceled on the server", canceled.live("care_completions").single().isNull("canceled_at"))
        assertEquals(today.toString(), canceled.live("fertilizing_schedules").single().getString("next_due_on"))

        // X comes back to the screen: it reads the server and shows Y's cancel and the reopened fertilizing.
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        awaitText("care-history-0", "취소됨", timeout = 60_000)
        awaitText("detail-care-fertilizing", "다음 $today (오늘)")
        tap("back")
        awaitText("today-care-fertilizing-1", "비료 오늘", merged = true)

        // Y deletes the plant: one request carrying the care rows as children; the server deletes them together.
        runBlocking {
            val plant = PlantRepository(y.db).getAll().single()
            assertTrue(PlantRepository(y.db).delete(plant.id) is PlantDeleteResult.Deleted)
            assertEquals(0, y.queue.send(userA))
            assertEquals(0, y.queue.count(userA))
        }
        val deleted = LocalSupabase.ownRows(token)
        for (table in listOf("plants", "fertilizing_schedules", "repotting_schedules", "care_completions")) {
            assertEquals(table, 0, deleted.live(table).size)
            assertEquals(table, 1, deleted.getJSONArray(table).length())
        }
        val deletedAt = listOf("plants", "fertilizing_schedules", "repotting_schedules", "care_completions")
            .map { deleted.getJSONArray(it).getJSONObject(0).getString("deleted_at") }.distinct()
        assertEquals("deleted together", 1, deletedAt.size)

        // X reconnects: the plant leaves its list with its care, and today's list is empty again.
        airplaneMode(true)
        airplaneMode(false)
        awaitTag("plants-empty", 60_000)
        awaitNoTag("today-care-fertilizing-1")
        runBlocking { assertEquals(emptyList<Any>(), CareRepository(LeafdamEnvironment.database(context)).schedules()) }

        // Another account reads none of A's care rows.
        val (_, tokenB, _) = newAccount("care-b")
        val other = LocalSupabase.ownRows(tokenB)
        for (table in listOf("fertilizing_schedules", "repotting_schedules", "care_completions")) {
            assertEquals(table, 0, other.getJSONArray(table).length())
        }
    }
}
