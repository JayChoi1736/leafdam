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
import app.leafdam.data.CloseResult
import app.leafdam.data.DeleteRepeatResult
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.SyncConflicts
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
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

/**
 * Two devices of one account changing the same records on the local Supabase
 * (docs/sync-conflicts.md). Device X is the app on the emulator; device Y is a second client inside
 * the test with its own Room file and session. CF-1, SYNC-06: Y's change reaches the server first,
 * X changes the same record in real airplane mode and comes back later, so only X shows 충돌 and
 * the conflict screen; the value picked there (the other device's, then X's own) ends up the same
 * on X, Y and the server. CF-4, SYNC-05: both complete the same watering offline, both keep two
 * records with the same-day notice, and "하나 지우기" on X leaves one on X, Y and the server; when
 * the two records share one millisecond and X and Y each delete one before hearing of the other,
 * they delete the same one and one is still left everywhere. Needs
 * server settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class ConflictLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("conflict-e2e-device-y.db")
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
        val home = File(context.cacheDir, "e2e-conflict-device-y").also { it.deleteRecursively() }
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

    /** X signs a new account in and adds 몬스테라 in 거실; returns (email, token, user id). */
    private fun signInOnTheAppWithAPlant(prefix: String): Triple<String, String, String> {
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
        return Triple(email, token, userId)
    }

    @Test
    fun onlyTheLaterDeviceShowsTheConflictAndThePickedValueIsTheSameOnBothDevicesAndTheServer() {
        val (email, token, userA) = signInOnTheAppWithAPlant("conflict-edit")
        tap("add-growth")
        type("growth-memo", "흙 마름")
        tap("save")
        awaitText("growth-0", "흙 마름", merged = true)
        listOf("sync-detail-plant", "sync-growth-0").forEach { awaitNoTag(it, 60_000) }

        // Device Y restores the account, changes the note and sends it: the server has version 2.
        val y = Device().also { device = it }
        runBlocking {
            y.signIn(email, userA)
            assertEquals(NOTHING.copy(written = 2), y.queue.pull(userA))
            val plant = PlantRepository(y.db).getAll().single()
            val note = GrowthRepository(y.db).recordsFor(plant.id).single()
            assertTrue(GrowthRepository(y.db).save(note.id, plant.id, note.epochDay, "물 500ml", null, System.currentTimeMillis()) is GrowthSaveResult.Saved)
            assertEquals(0, y.queue.send(userA))
        }

        // X, which has not read it, changes the same note in airplane mode and comes back later (SYNC-06).
        airplaneMode(true)
        tap("growth-0")
        type("growth-memo", "물 300ml")
        tap("save")
        awaitText("sync-growth-0", "동기화 대기")
        airplaneMode(false)
        awaitText("sync-growth-0", "다른 기기에서 바뀐 기록은 보내지 않았어요.", timeout = 60_000)
        awaitText("growth-0", "물 300ml", merged = true)
        awaitText("open-conflicts", "동기화 충돌 해결 (1건)", merged = true)
        val serverNote = { LocalSupabase.ownRows(token).getJSONArray("growth_records").getJSONObject(0) }
        assertEquals(listOf("물 500ml", "2"), serverNote().let { listOf(it.getString("memo"), it.get("server_version").toString()) })
        runBlocking {
            assertEquals("the device that synced first has nothing to pick", 0, y.queue.count(userA))
            assertEquals(emptyList<Any>(), SyncConflicts(y.db).forPlant(PlantRepository(y.db).getAll().single().id))
        }

        // 5a: X takes the other device's value. Nothing is written; X, Y and the server all say 물 500ml.
        tap("open-conflicts")
        awaitText("conflict-mine-0", "물 300ml")
        awaitText("conflict-theirs-0", "물 500ml")
        tap("take-theirs-0")
        awaitText("growth-0", "물 500ml", merged = true)
        awaitNoTag("sync-growth-0")
        assertEquals(listOf("물 500ml", "2"), serverNote().let { listOf(it.getString("memo"), it.get("server_version").toString()) })
        runBlocking {
            assertEquals(NOTHING, y.queue.pull(userA))
            assertEquals("물 500ml", GrowthRepository(y.db).recordsFor(PlantRepository(y.db).getAll().single().id).single().memo)
        }

        // 5b on the plant: Y renames it first, X renames it in airplane mode and keeps its own value.
        runBlocking {
            val plant = PlantRepository(y.db).getAll().single()
            PlantRepository(y.db).update(plant.copy(name = "몬스테라 큰 화분"))
            assertEquals(0, y.queue.send(userA))
        }
        airplaneMode(true)
        tap("edit-plant")
        type("plant-name", "몬스테라 작은 화분")
        tap("save")
        awaitText("sync-detail-plant", "동기화 대기")
        airplaneMode(false)
        awaitText("sync-detail-plant", "다른 기기에서 바뀐 기록은 보내지 않았어요.", timeout = 60_000)
        awaitText("detail-name", "몬스테라 작은 화분")
        tap("open-conflicts")
        awaitText("conflict-mine-0", "이 기기: 몬스테라 작은 화분, 거실")
        awaitText("conflict-theirs-0", "다른 기기: 몬스테라 큰 화분, 거실")
        tap("keep-mine-0")
        awaitText("detail-name", "몬스테라 작은 화분")
        awaitNoTag("sync-detail-plant", 60_000)
        val serverPlant = LocalSupabase.ownRows(token).getJSONArray("plants").getJSONObject(0)
        assertEquals(listOf("몬스테라 작은 화분", "3"), listOf(serverPlant.getString("name"), serverPlant.get("server_version").toString()))
        runBlocking {
            assertEquals(NOTHING.copy(written = 1), y.queue.pull(userA))
            assertEquals(listOf("몬스테라 작은 화분"), PlantRepository(y.db).getAll().map { it.name })
            assertEquals(0, y.queue.count(userA))
            assertEquals(emptyList<Any>(), SyncConflicts(y.db).forPlant(PlantRepository(y.db).getAll().single().id))
        }
        assertEquals(1, LocalSupabase.ownRows(token).getJSONArray("growth_records").length())
    }

    @Test
    fun twoCompletionsOfOneDayStayUntilOneIsDeletedAndThenOneIsLeftEverywhere() {
        val (email, token, userA) = signInOnTheAppWithAPlant("same-day")
        tap("edit-schedule")
        type("schedule-interval", "7")
        type("schedule-next-in", "0")
        tap("save")
        awaitTag("detail-next-due")
        listOf("sync-detail-plant", "sync-schedule").forEach { awaitNoTag(it, 60_000) }
        tap("back")

        val y = Device().also { device = it }
        runBlocking {
            y.signIn(email, userA)
            assertEquals(NOTHING.copy(written = 2), y.queue.pull(userA))
        }

        // SYNC-05: X and Y both complete today's watering offline; X comes back first, then Y.
        airplaneMode(true)
        tap("done-1")
        awaitTag("today-empty")
        runBlocking {
            val plant = PlantRepository(y.db).getAll().single()
            val due = WateringScheduleRepository(y.db).scheduleFor(plant.id)!!.nextDueEpochDay
            val closed = WateringRepository(y.db).close(
                plant.id, due, WateringEventKind.COMPLETED, "w-y-${UUID.randomUUID()}", System.currentTimeMillis(), TimeZone.currentSystemDefault(),
            )
            assertTrue(closed is CloseResult.Closed)
        }
        airplaneMode(false)
        awaitNoTag("sync-plant-1", 60_000)
        runBlocking {
            assertEquals("the same schedule date on both is nothing to pick", 0, y.queue.send(userA))
            assertEquals(emptyList<Any>(), SyncConflicts(y.db).forPlant(PlantRepository(y.db).getAll().single().id))
            assertEquals(NOTHING.copy(written = 1), y.queue.pull(userA))
        }
        assertEquals(2, LocalSupabase.ownRows(token).getJSONArray("care_events").objects().count { it.isNull("deleted_at") })

        // X comes back to the screen, reads Y's record and shows both with the notice; no conflict screen.
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        tap("plant-item-1")
        awaitText("same-day-0", "같은 날 두 번 기록됨", timeout = 60_000)
        awaitTag("history-1")
        assertEquals(0, compose.onAllNodesWithTag("open-conflicts", useUnmergedTree = true).fetchSemanticsNodes().size)

        // 하나 지우기 on X: one is left on X, on the server, and on Y after its next pull.
        tap("delete-repeat-0")
        tap("confirm-delete-repeat")
        awaitNoTag("same-day-0")
        awaitNoTag("history-1")
        compose.waitUntil(60_000) {
            LocalSupabase.ownRows(token).getJSONArray("care_events").objects().count { it.isNull("deleted_at") } == 1
        }
        runBlocking {
            assertEquals(NOTHING.copy(removed = 1), y.queue.pull(userA))
            val plant = PlantRepository(y.db).getAll().single()
            val history = WateringRepository(y.db).historyFor(plant.id)
            assertEquals(1, history.size)
            assertEquals(emptyList<Any>(), WateringRepository(y.db).sameDayCompletionsFor(plant.id))
            assertEquals(0, y.queue.count(userA))
        }
        val events = LocalSupabase.ownRows(token).getJSONArray("care_events").objects()
        assertEquals("both records stay on the server, one as a tombstone", 2, events.size)
    }

    @Test
    fun bothDevicesDeletingOneOfTwoCompletionsOfTheSameMillisecondLeaveTheSameOneEverywhere() {
        val (email, token, userA) = signInOnTheAppWithAPlant("same-ms")
        tap("edit-schedule")
        type("schedule-interval", "7")
        type("schedule-next-in", "0")
        tap("save")
        awaitTag("detail-next-due")
        listOf("sync-detail-plant", "sync-schedule").forEach { awaitNoTag(it, 60_000) }
        tap("back")

        val y = Device().also { device = it }
        val yWatering = WateringRepository(y.db)
        val yPlant = runBlocking {
            y.signIn(email, userA)
            assertEquals(NOTHING.copy(written = 2), y.queue.pull(userA))
            PlantRepository(y.db).getAll().single().id
        }

        // SYNC-05 at the very same millisecond: X completes and sends; Y, which has not read it,
        // completes the same watering at X's instant and sends too. Each device keys its own record
        // "w-…" and the other's by its server id, so local ids order the two differently on each.
        tap("done-1")
        awaitTag("today-empty")
        awaitNoTag("sync-plant-1", 60_000)
        val appWatering = WateringRepository(LeafdamEnvironment.database(context))
        val instant = runBlocking { appWatering.historyFor(1).single().occurredAtEpochMillis }
        runBlocking {
            val due = WateringScheduleRepository(y.db).scheduleFor(yPlant)!!.nextDueEpochDay
            val closed = yWatering.close(yPlant, due, WateringEventKind.COMPLETED, "w-y-${UUID.randomUUID()}", instant, TimeZone.currentSystemDefault())
            assertTrue(closed is CloseResult.Closed)
            assertEquals("the same schedule date on both is nothing to pick", 0, y.queue.send(userA))
            assertEquals(NOTHING.copy(written = 1), y.queue.pull(userA))
        }
        val both = LocalSupabase.ownRows(token).getJSONArray("care_events").objects()
        assertEquals(2, both.size)
        assertEquals("one millisecond", 1, both.map { it.getString("occurred_at") }.distinct().size)

        // X reads Y's record on its next connection and shows the two with the notice.
        airplaneMode(true)
        airplaneMode(false)
        tap("plant-item-1")
        awaitText("same-day-0", "같은 날 두 번 기록됨", timeout = 60_000)
        awaitTag("history-1")

        // Both delete one while neither knows of the other's deletion: X in airplane mode, Y not sending yet.
        airplaneMode(true)
        tap("delete-repeat-0")
        tap("confirm-delete-repeat")
        awaitNoTag("same-day-0")
        awaitNoTag("history-1")
        runBlocking {
            val repeat = yWatering.sameDayCompletionsFor(yPlant).single().repeat
            assertEquals(DeleteRepeatResult.DELETED, yWatering.deleteRepeat(repeat.id))
        }
        airplaneMode(false)
        val tombstones = { LocalSupabase.ownRows(token).getJSONArray("care_events").objects().filterNot { it.isNull("deleted_at") } }
        compose.waitUntil(60_000) { tombstones().size == 1 }
        runBlocking { assertEquals("the same row is already deleted there: nothing to choose", 0, y.queue.send(userA)) }

        // One completion is left on the server, on X and on Y, and it is the same one: the earlier by server id.
        val events = LocalSupabase.ownRows(token).getJSONArray("care_events").objects()
        val live = events.filter { it.isNull("deleted_at") }.map { it.getString("id") }
        val deleted = tombstones().map { it.getString("id") }
        assertEquals(1, live.size)
        assertEquals(1, deleted.size)
        assertTrue("the later server id is the one deleted", live.single() < deleted.single())
        runBlocking {
            assertEquals(NOTHING, y.queue.pull(userA))
            assertEquals(0, y.queue.count(userA))
            val kept = listOf(appWatering.historyFor(1).single().id, yWatering.historyFor(yPlant).single().id)
            assertTrue("X and Y keep the server's row: $kept, ${live.single()}", live.single() in kept)
        }
        awaitTag("history-0")
        assertEquals(0, compose.onAllNodesWithTag("same-day-0", useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
