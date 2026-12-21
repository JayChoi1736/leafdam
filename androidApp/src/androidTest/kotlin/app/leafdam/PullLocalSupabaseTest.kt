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
import app.leafdam.data.ChangeQueue
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Two devices of one account meeting on the local Supabase (docs/sync-pull.md). Device X is the app
 * on the emulator; device Y is a second client inside the test with its own Room file and its own
 * session. Y starts empty and gets everything X saved (ACC-09); Y's changes reach X's screens when
 * X comes back to the screen; a note deleted on the server leaves both after X reconnects and never
 * comes back, nor reaches a third empty device; and account B on Y gets none of A's rows. Needs
 * server settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class PullLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFiles = listOf("pull-e2e-device-y.db", "pull-e2e-device-z.db").map { context.getDatabasePath(it) }
    private val devices = mutableListOf<Device>()

    /** Device Y and Z keep their sessions in memory only. */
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

    /** Another device of the account: its own Room file, photo files, session and change queue. */
    private inner class Device(file: File) {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, file.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-${file.nameWithoutExtension}").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }

        init {
            devices += this
        }

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        suspend fun signOut() {
            AccountPartitions(db).show(Partition.Guest)
            assertEquals(AuthOutcome.SignedOut, accounts.signOut())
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
        devices.forEach { it.close() }
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        deviceFiles.forEach { context.deleteDatabase(it.absolutePath) }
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

    /** Waits for [tag] to read [expected] (a card's texts merged); on timeout says what it read. */
    private fun awaitText(tag: String, expected: String, merged: Boolean = false, timeout: Long = 20_000) {
        try {
            compose.waitUntil(timeout) { texts(tag, merged).any { expected in it } }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$expected', found ${texts(tag, merged)}", e)
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun userIdOf(token: String): String =
        JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")

    private fun newAccount(prefix: String): Triple<String, String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        return Triple(email, token, userIdOf(token))
    }

    @Test
    fun twoDevicesOfOneAccountMeetOnTheServerAndAnotherAccountGetsNothing() {
        val (email, token, userA) = newAccount("pull-a")

        // Device X, the app: a plant with a schedule due today, watered, and a growth note; all sent.
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userA) }
        tap("add-plant")
        type("plant-name", "몬스테라")
        type("plant-location", "거실")
        tap("save")
        tap("plant-item-1")
        tap("edit-schedule")
        type("schedule-interval", "7")
        type("schedule-next-in", "0")
        tap("save")
        awaitTag("detail-next-due")
        tap("back")
        tap("done-1")
        awaitTag("today-empty")
        tap("plant-item-1")
        tap("add-growth")
        type("growth-memo", "새 잎")
        tap("save")
        awaitText("growth-0", "새 잎", merged = true)
        listOf("sync-detail-plant", "sync-schedule", "sync-history-0", "sync-growth-0").forEach { awaitNoTag(it, 60_000) }
        val server = LocalSupabase.ownRows(token)
        listOf("plants", "watering_schedules", "care_events", "growth_records").forEach { assertEquals(it, 1, server.getJSONArray(it).length()) }

        // Device Y: an empty device signs in as A and gets every record (ACC-09), with nothing queued.
        val y = Device(deviceFiles[0])
        runBlocking {
            y.signIn(email, userA)
            assertEquals(PullResult(written = 4, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userA))
            val plant = PlantRepository(y.db).getAll().single()
            assertEquals("몬스테라" to "거실", plant.name to plant.location)
            val xSchedule = server.getJSONArray("watering_schedules").getJSONObject(0)
            val schedule = WateringScheduleRepository(y.db).scheduleFor(plant.id)!!
            assertEquals(7, schedule.intervalDays)
            assertEquals(xSchedule.getString("next_due_on"), kotlinx.datetime.LocalDate.fromEpochDays(schedule.nextDueEpochDay).toString())
            assertEquals(listOf(WateringEventKind.COMPLETED), WateringRepository(y.db).historyFor(plant.id).map { it.kind })
            val note = GrowthRepository(y.db).recordsFor(plant.id).single()
            assertEquals("새 잎", note.memo)
            assertEquals(0, y.queue.count(userA))

            // Y renames the plant and edits the note; both go to the server on the versions Y pulled.
            PlantRepository(y.db).update(plant.copy(name = "몬스테라 큰 화분"))
            val saved = GrowthRepository(y.db).save(note.id, plant.id, note.epochDay, "새 잎 2장", null, System.currentTimeMillis())
            assertTrue(saved is GrowthSaveResult.Saved)
            assertEquals(0, y.queue.send(userA))
        }

        // X comes back to the screen (app entry): it reads the server and shows Y's changes.
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        awaitText("detail-name", "몬스테라 큰 화분", timeout = 60_000)
        awaitText("growth-0", "새 잎 2장", merged = true, timeout = 60_000)
        assertNull("nothing waits on X", texts("sync-detail-plant", merged = false).firstOrNull())

        // The note is deleted on the server (sync_write op delete, as another client would).
        val record = LocalSupabase.ownRows(token).getJSONArray("growth_records").getJSONObject(0)
        val delete = JSONObject()
            .put("request_id", UUID.randomUUID().toString())
            .put("table_name", "growth_records")
            .put("op", "delete")
            .put("base_version", record.getLong("server_version"))
            .put("row_data", JSONObject().put("id", record.getString("id")).put("user_id", userA))
        val (status, answer) = LocalSupabase.http("POST", "${LocalSupabase.api}/rest/v1/rpc/sync_write", delete.toString(), bearer = token)
        assertEquals(answer, 200, status)
        assertEquals("applied", JSONObject(answer).getString("status"))

        // X reconnects: the note leaves the screen; Y's next pull takes it off too, and pulling again brings nothing back.
        airplaneMode(true)
        airplaneMode(false)
        awaitTag("growth-empty", 60_000)
        runBlocking {
            assertEquals(PullResult(0, 1, 0, emptyList()), y.queue.pull(userA))
            assertEquals(PullResult(0, 0, 0, emptyList()), y.queue.pull(userA))
            assertEquals(emptyList<Any>(), GrowthRepository(y.db).recordsFor(PlantRepository(y.db).getAll().single().id))

            // A third, empty device restores the account without the deleted note.
            val z = Device(deviceFiles[1])
            z.signIn(email, userA)
            assertEquals(PullResult(3, 0, 0, emptyList()), z.queue.pull(userA))
            assertEquals(listOf("몬스테라 큰 화분"), PlantRepository(z.db).getAll().map { it.name })
            assertEquals(emptyList<Any>(), GrowthRepository(z.db).recordsFor(PlantRepository(z.db).getAll().single().id))
        }
        awaitText("detail-name", "몬스테라 큰 화분")

        // Account B signs in on Y: none of A's rows, and A's rows can no longer be read there.
        val (emailB, tokenB, userB) = newAccount("pull-b")
        runBlocking {
            y.signOut()
            y.signIn(emailB, userB)
            assertEquals(PullResult(0, 0, 0, emptyList()), y.queue.pull(userB))
            assertEquals(emptyList<Any>(), PlantRepository(y.db).getAll())
            assertNull("A's rows need A's session", y.queue.pull(userA))
            PlantRepository(y.db).add("스투키")
            assertEquals(0, y.queue.send(userB))
            assertEquals(PullResult(0, 0, 0, emptyList()), y.queue.pull(userB))
            assertEquals(listOf("스투키"), PlantRepository(y.db).getAll().map { it.name })
        }
        assertEquals(listOf("스투키"), LocalSupabase.ownRows(tokenB).getJSONArray("plants").objects().map { it.getString("name") })
        assertEquals(listOf("몬스테라 큰 화분"), LocalSupabase.ownRows(token).getJSONArray("plants").objects().map { it.getString("name") })
        assertEquals(0, LocalSupabase.ownRows(tokenB).getJSONArray("growth_records").length())
    }
}
