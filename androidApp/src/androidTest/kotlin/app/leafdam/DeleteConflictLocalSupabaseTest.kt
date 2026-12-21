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
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.RecordedDate
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.buildLeafdamDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val NOTHING = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

private const val DAY = 86_400_000L

/**
 * Deletion against change between two devices of one account on the local Supabase
 * (docs/sync-conflicts.md CF-2, CF-3). Device X is the app on the emulator; device Y is a second
 * client inside the test with its own Room file and session. Only the device that syncs later
 * is asked, on the conflict screen; until it picks nothing of either side is lost, and the pick
 * ends the same on X, Y and the server. SYNC-09: Y deletes the plant with its history E1, E2
 * while X records E9 in real airplane mode; "식물 삭제 유지" leaves no trace of P1 or E9 anywhere,
 * "식물 되살리기" brings P1 back with E1, E2, E9 and the same ids. SYNC-07 on the plant: X's
 * offline rename of the deleted plant is part of the same pick. SYNC-08 on the plant: X deletes
 * the plant offline while Y waters it; X is asked from the home screen. Needs server settings in
 * the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class DeleteConflictLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("delete-conflict-e2e-device-y.db")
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

    /** Device Y: its own Room file, photo files, session and change queue. */
    private inner class Device {
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, deviceFile.absolutePath).buildLeafdamDatabase()
        val home = File(context.cacheDir, "e2e-delete-conflict-device-y").also { it.deleteRecursively() }
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }
        val plants = PlantRepository(db)
        val watering = WateringRepository(db)

        suspend fun signIn(email: String, userId: String) {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
        }

        fun close() {
            db.close()
            runBlocking { accounts.close() }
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

    /**
     * Waits for [done] after the app's connection came back. The first request right after the
     * network returns can still fail while routes come up; leaving and coming back to the app
     * starts the next send and read at once, as a user would.
     */
    private fun afterReconnect(done: () -> Boolean) {
        repeat(3) {
            try {
                compose.waitUntil(20_000) { done() }
                return
            } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                scenario!!.moveToState(Lifecycle.State.CREATED)
                scenario!!.moveToState(Lifecycle.State.RESUMED)
            }
        }
        compose.waitUntil(20_000) { done() }
    }

    private fun has(tag: String, text: String? = null, merged: Boolean = false): Boolean =
        if (text == null) count(tag) > 0 else texts(tag, merged).any { text in it }

    private fun count(tag: String): Int = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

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

    /** The server's rows of [table] for [token]'s account, tombstones included. */
    private fun rows(token: String, table: String): List<JSONObject> = LocalSupabase.ownRows(token).getJSONArray(table).objects()

    private fun live(token: String, table: String): List<JSONObject> = rows(token, table).filter { it.isNull("deleted_at") }

    private fun ids(rows: List<JSONObject>): List<String> = rows.map { it.getString("id") }.sorted()

    /**
     * X signs a new account in and adds 몬스테라 in 거실, due today every 7 days; Y signs in, reads
     * it and records E1 (completed 3 days ago) and E2 (snoozed yesterday); X reads them.
     * Returns (token, user id, Y).
     */
    private fun twoDevicesWithHistory(prefix: String): Triple<String, String, Device> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val token = LocalSupabase.accessToken(email, password)
        val userId = userIdOf(token)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.waitUntil(20_000) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userId) }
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
        listOf("sync-detail-plant", "sync-schedule").forEach { awaitNoTag(it, 60_000) }

        val y = Device().also { device = it }
        runBlocking {
            y.signIn(email, userId)
            assertEquals(NOTHING.copy(written = 2), y.queue.pull(userId))
            val plant = y.plants.getAll().single().id
            val due = checkNotNull(app.leafdam.data.WateringScheduleRepository(y.db).scheduleFor(plant)).nextDueEpochDay
            val now = System.currentTimeMillis()
            val zone = kotlinx.datetime.TimeZone.currentSystemDefault().id
            assertTrue(y.watering.record(WateringEvent("e1-${UUID.randomUUID()}", plant, WateringEventKind.COMPLETED, now - 3 * DAY, RecordedDate.Fixed(due - 3, zone))))
            assertTrue(y.watering.record(WateringEvent("e2-${UUID.randomUUID()}", plant, WateringEventKind.SNOOZED, now - DAY, RecordedDate.Fixed(due - 1, zone))))
            assertEquals(0, y.queue.send(userId))
        }
        assertEquals(2, live(token, "care_events").size)
        // X reads E1 and E2 on its next connection.
        airplaneMode(true)
        airplaneMode(false)
        afterReconnect { has("history-1") }
        tap("back")
        return Triple(token, userId, y)
    }

    /**
     * SYNC-09 up to the pick: Y deletes P1 with E1 and E2 and sends it while X, which has not read
     * it, records E9 and renames P1 in airplane mode; X comes back later.
     */
    private fun plantDeletedWhileTheAppRecordsOffline(prefix: String): Triple<String, String, Device> {
        val (token, userId, y) = twoDevicesWithHistory(prefix)
        val before = live(token, "care_events")
        assertEquals(2, before.size)

        runBlocking {
            assertTrue(y.plants.delete(y.plants.getAll().single().id) is PlantDeleteResult.Deleted)
            assertEquals(0, y.queue.send(userId))
        }
        assertEquals(emptyList<JSONObject>(), live(token, "plants") + live(token, "care_events") + live(token, "watering_schedules"))
        airplaneMode(true)
        tap("done-1")
        awaitTag("today-empty")
        tap("plant-item-1")
        tap("edit-plant")
        type("plant-name", "몬스테라 큰 화분")
        tap("save")
        awaitText("detail-name", "몬스테라 큰 화분")
        awaitText("sync-detail-plant", "동기화 대기")
        airplaneMode(false)

        // Only X is asked; until it picks it keeps P1 with E1, E2 and E9, and the server has no E9.
        // E9 (the newest, first in the history) may wait for a retry if the first send met the
        // network still coming up; it joins the plant's conflict once sent.
        afterReconnect { has("sync-history-0", "동기화 충돌") && has("sync-detail-plant", "동기화 충돌") }
        awaitText("open-conflicts", "동기화 충돌 해결 (1건)", merged = true)
        awaitTag("history-2")
        assertEquals(before.map { it.getString("id") }.sorted(), ids(rows(token, "care_events")))
        runBlocking {
            assertEquals("the device that synced first has nothing to pick", 0, y.queue.count(userId))
            assertEquals(emptyList<Any>(), DeleteConflicts(y.db).deletedPlants())
        }
        tap("open-conflicts")
        awaitText("deletion-0", "몬스테라 큰 화분 · 이 기기에서 보내지 못한 기록 2건")
        return Triple(token, userId, y)
    }

    @Test
    fun sync09KeepingThePlantDeletedLeavesNoTraceOfItOrTheOfflineRecordAnywhere() {
        val (token, userId, y) = plantDeletedWhileTheAppRecordsOffline("delete-keep")
        val versions = { rows(token, "care_events").map { it.getString("id") + "@" + it.get("server_version") }.sorted() }
        val writes = versions()
        tap("deletion-delete-0")
        awaitTag("plants-empty")
        assertEquals(0, count("plant-item-1"))
        // Nothing was sent: the tombstones are as Y left them, and E9 never reached the server.
        assertEquals(writes, versions())
        assertEquals(emptyList<JSONObject>(), live(token, "plants") + live(token, "care_events") + live(token, "watering_schedules"))
        assertEquals(2, rows(token, "care_events").size)
        runBlocking {
            assertEquals(NOTHING, y.queue.pull(userId))
            assertEquals(emptyList<Any>(), y.plants.getAll())
            assertEquals(0, y.queue.count(userId))
        }
        // The next connection changes nothing either.
        airplaneMode(true)
        airplaneMode(false)
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        Thread.sleep(5_000)
        awaitTag("plants-empty")
        assertEquals(0, count("plant-item-1"))
        assertEquals(writes, versions())
    }

    @Test
    fun sync09BringingThePlantBackRestoresItsHistoryAndTheOfflineRecordWithTheSameIds() {
        val (token, userId, y) = plantDeletedWhileTheAppRecordsOffline("delete-revive")
        val plantId = rows(token, "plants").single().getString("id")
        val history = ids(rows(token, "care_events"))
        tap("deletion-keep-0")
        awaitText("detail-name", "몬스테라 큰 화분")
        listOf("sync-detail-plant", "sync-schedule", "sync-history-0", "sync-history-1", "sync-history-2").forEach { awaitNoTag(it, 60_000) }
        awaitTag("history-2")
        assertEquals(0, count("open-conflicts"))

        // The server has P1 back with its id, its schedule, E1, E2 and E9: three live records, no copy.
        compose.waitUntil(60_000) { live(token, "care_events").size == 3 }
        val plants = rows(token, "plants")
        assertEquals(listOf(plantId), plants.map { it.getString("id") })
        assertEquals("몬스테라 큰 화분", plants.single().getString("name"))
        assertTrue(plants.single().isNull("deleted_at"))
        val events = live(token, "care_events")
        assertEquals(3, rows(token, "care_events").size)
        assertTrue("E1 and E2 keep their ids", ids(events).containsAll(history))
        assertEquals(1, live(token, "watering_schedules").size)
        runBlocking {
            y.queue.pull(userId)
            val plant = y.plants.getAll().single()
            assertEquals("몬스테라 큰 화분", plant.name)
            assertEquals(3, y.watering.historyFor(plant.id).size)
            assertEquals(0, y.queue.count(userId))
            assertEquals(NOTHING, y.queue.pull(userId))
        }
    }

    @Test
    fun sync08TheDeviceThatDeletedAChangedPlantIsAskedFromTheHomeScreenAndDeletingAnywayDeletesItEverywhere() {
        val (token, userId, y) = twoDevicesWithHistory("delete-anyway")
        val plantId = rows(token, "plants").single().getString("id")

        // Y waters P1 and sends it; X, which has not read it, deletes P1 in airplane mode and comes back later.
        runBlocking {
            val plant = y.plants.getAll().single().id
            val due = checkNotNull(app.leafdam.data.WateringScheduleRepository(y.db).scheduleFor(plant)).nextDueEpochDay
            val closed = y.watering.close(
                plant, due, WateringEventKind.COMPLETED, "e3-${UUID.randomUUID()}", System.currentTimeMillis(), kotlinx.datetime.TimeZone.currentSystemDefault(),
            )
            assertTrue(closed is app.leafdam.data.CloseResult.Closed)
            assertEquals(0, y.queue.send(userId))
        }
        airplaneMode(true)
        tap("plant-item-1")
        tap("delete-plant")
        tap("confirm-delete-plant")
        awaitTag("plants-empty")
        airplaneMode(false)

        // The deletion waits: nothing of Y's is deleted, and X shows the held deletion on its home screen.
        afterReconnect { has("held-delete-1") }
        assertEquals(3, live(token, "care_events").size)
        assertEquals(listOf(plantId), ids(live(token, "plants")))
        runBlocking { assertEquals(0, y.queue.count(userId)) }
        tap("held-delete-1")
        awaitText("deletion-0", "다른 기기의 식물: 몬스테라 · 기록 4건")
        tap("deletion-delete-0")
        awaitNoTag("held-delete-1", 60_000)
        awaitTag("plants-empty")
        compose.waitUntil(60_000) { live(token, "plants").isEmpty() }
        assertEquals(emptyList<JSONObject>(), live(token, "care_events") + live(token, "watering_schedules"))
        assertEquals(3, rows(token, "care_events").size)
        runBlocking {
            assertEquals(NOTHING.copy(removed = 1), y.queue.pull(userId))
            assertEquals(emptyList<Any>(), y.plants.getAll())
            assertEquals(0, y.queue.count(userId))
        }
    }
}
