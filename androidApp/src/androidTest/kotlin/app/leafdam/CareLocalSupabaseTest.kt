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
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.ChangeQueue
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflictKind
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.EditResult
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.RecordValues
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.SyncConflicts
import app.leafdam.data.buildLeafdamDatabase
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
 * the server and X; another account reads none of it. A third client Z deletes a plant that Y then
 * brings back (CF-3): the plant reaches the server before the care Y saved after the conflict, a
 * refusal whose answer was lost does not come back as a conflict, a schedule Y changed while the
 * conflict waited goes with no conflict of its own, and the recorded answer of a write
 * whose answer was lost does not take back a version this device knows. The revive table repeats the shared
 * CareReviveTableTest's cases on the server's rules, with Y or a third client R bringing the plant
 * back. Needs
 * server settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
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
    private val otherDeviceFile = context.getDatabasePath("care-e2e-device-z.db")
    private val thirdDeviceFile = context.getDatabasePath("care-e2e-device-r.db")
    private val devices = mutableListOf<Device>()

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
        /** The tables of this device's sync_write requests that reached the server, in order. */
        val writes = CopyOnWriteArrayList<String>()

        /** This device's plant writes get a 503 without reaching the server; its other writes go through. */
        @Volatile
        var plantWritesFail = false

        /** The server writes this device's next write of this table, and its answer is lost on the way back. */
        @Volatile
        var loseAnswerOf: String? = null

        /** This device's next write of this table fails before it leaves: the server never gets it. */
        @Volatile
        var dropNextOf: String? = null

        /** Runs once, right after this device's next plant write is answered: another device acting the moment the plant is back. */
        @Volatile
        var afterPlantWrite: (() -> Unit)? = null

        private val engine = OkHttp.create {
            addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    val table = if (request.url.encodedPath != "/rest/v1/rpc/sync_write") null else {
                        Regex("\"table_name\"\\s*:\\s*\"([a-z_]+)\"").find(Buffer().also { request.body?.writeTo(it) }.readUtf8())?.groupValues?.get(1)
                    }
                    if (table != null && table == dropNextOf) {
                        dropNextOf = null
                        throw IOException("not sent")
                    }
                    if (table == "plants" && plantWritesFail) {
                        return@Interceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(503).message("Service Unavailable")
                            .body("""{"code":"PGRST000","details":null,"hint":null,"message":"unavailable"}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    val response = chain.proceed(request).also { if (table != null) writes += table }
                    if (table == "plants") {
                        afterPlantWrite?.let {
                            afterPlantWrite = null
                            it()
                        }
                    }
                    if (table != null && table == loseAnswerOf) {
                        loseAnswerOf = null
                        response.close()
                        throw IOException("answer lost")
                    }
                    response
                },
            )
        }
        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), httpEngine = engine, lifecycleCallbacks = false)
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
        devices.forEach { it.close() }
        devices.clear()
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        context.deleteDatabase(deviceFile.absolutePath)
        context.deleteDatabase(otherDeviceFile.absolutePath)
        context.deleteDatabase(thirdDeviceFile.absolutePath)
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
        val y = Device(deviceFile).also { devices += it }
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

    // CF-3 on the server's rules (QA on d61b180): Y's fertilizing change meets Z's plant deletion; Y, offline,
    // adds a repotting schedule and brings the plant back. Y's plant write is refused once: nothing under the
    // plant reaches the server before it. Then the plant comes back and the care follows with no second pick.
    @Test
    fun bringingAPlantBackSendsItBeforeTheCareSavedAfterTheConflict() {
        val (email, token, userA) = newAccount("care-revive")
        val today = java.time.LocalDate.now().toEpochDay()
        val z = Device(otherDeviceFile).also { devices += it }
        val y = Device(deviceFile).also { devices += it }
        runBlocking {
            z.signIn(email, userA)
            y.signIn(email, userA)
            val plantZ = PlantRepository(z.db).add("몬스테라", "거실")
            CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, CareType.FERTILIZING, 30, today))
            assertEquals(0, z.queue.send(userA))
            y.queue.pull(userA)
            val plantY = PlantRepository(y.db).getAll().single()
            assertTrue(PlantRepository(z.db).delete(plantZ.id) is PlantDeleteResult.Deleted)
            assertEquals(0, z.queue.send(userA))

            val careY = CareRepository(y.db)
            careY.saveSchedule(CareSchedule(plantY.id, CareType.FERTILIZING, 45, today))
            assertEquals("the change under the deleted plant waits for the user", 1, y.queue.send(userA))
            careY.saveSchedule(CareSchedule(plantY.id, CareType.REPOTTING, 365, today + 100)) // offline: not sent
            val conflict = DeleteConflicts(y.db).forPlant(plantY.id).single()
            assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
            assertEquals(emptyList<String>(), DeleteConflicts(y.db).resolve(conflict, DeleteChoice.KEEP))

            y.writes.clear()
            y.plantWritesFail = true
            assertEquals(3, y.queue.send(userA))
            assertEquals("nothing under the plant before it", emptyList<String>(), y.writes.toList())
            y.plantWritesFail = false
            assertEquals(0, y.queue.send(userA))
            assertEquals(listOf("plants", "repotting_schedules", "fertilizing_schedules"), y.writes.toList())
            assertEquals("no second pick", emptyList<Any>(), DeleteConflicts(y.db).forPlant(plantY.id))
        }
        val server = LocalSupabase.ownRows(token)
        assertEquals(1, server.live("plants").size)
        assertEquals(listOf(45, 365), listOf("fertilizing_schedules", "repotting_schedules").map { server.live(it).single().getInt("interval_days") })
        runBlocking {
            z.queue.pull(userA)
            val back = PlantRepository(z.db).getAll().single()
            assertEquals(
                listOf(CareType.FERTILIZING to 45, CareType.REPOTTING to 365),
                CareRepository(z.db).schedules().filter { it.plantId == back.id }.map { it.type to it.intervalDays },
            )
            assertEquals(0, y.queue.count(userA) + z.queue.count(userA))
        }
    }

    /**
     * Z makes a plant with [care] (type to interval) and sends it, Y gets it, Z deletes it. Y's
     * fertilizing change (45) then meets the deletion and waits for the user. Returns Y's plant id.
     */
    private suspend fun yChangesAPlantZDeleted(z: Device, y: Device, email: String, userA: String, care: Map<CareType, Int>): Long {
        val today = java.time.LocalDate.now().toEpochDay()
        z.signIn(email, userA)
        y.signIn(email, userA)
        val plantZ = PlantRepository(z.db).add("몬스테라", "거실")
        care.forEach { (type, days) -> CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, type, days, today)) }
        assertEquals(0, z.queue.send(userA))
        y.queue.pull(userA)
        val plantY = PlantRepository(y.db).getAll().single()
        assertTrue(PlantRepository(z.db).delete(plantZ.id) is PlantDeleteResult.Deleted)
        assertEquals(0, z.queue.send(userA))
        CareRepository(y.db).saveSchedule(CareSchedule(plantY.id, CareType.FERTILIZING, 45, today))
        assertEquals("the change under the deleted plant waits for the user", 1, y.queue.send(userA))
        return plantY.id
    }

    /** Y picks 식물 되살리기 and sends; Y's sync_write tables are returned in order and nothing waits or conflicts. */
    private suspend fun yBringsThePlantBack(y: Device, plantY: Long, userA: String): List<String> {
        val conflict = DeleteConflicts(y.db).forPlant(plantY).single()
        assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
        assertEquals(emptyList<String>(), DeleteConflicts(y.db).resolve(conflict, DeleteChoice.KEEP))
        y.writes.clear()
        assertEquals(0, y.queue.send(userA))
        assertEquals("no second pick", emptyList<Any>(), DeleteConflicts(y.db).forPlant(plantY))
        assertEquals("no conflict of a record", emptyList<Any>(), SyncConflicts(y.db).forPlant(plantY))
        return y.writes.toList()
    }

    /** The server and Z (after a pull) have one live plant with fertilizing 45 and repotting [repotting]; nothing waits. */
    private fun bothHaveTheSchedules(token: String, z: Device, y: Device, userA: String, repotting: Int) {
        val server = LocalSupabase.ownRows(token)
        assertEquals(1, server.live("plants").size)
        assertEquals(listOf(45, repotting), listOf("fertilizing_schedules", "repotting_schedules").map { server.live(it).single().getInt("interval_days") })
        runBlocking {
            z.queue.pull(userA)
            val back = PlantRepository(z.db).getAll().single()
            assertEquals(
                listOf(CareType.FERTILIZING to 45, CareType.REPOTTING to repotting),
                CareRepository(z.db).schedules().filter { it.plantId == back.id }.map { it.type to it.intervalDays },
            )
            assertEquals(0, y.queue.count(userA) + z.queue.count(userA))
        }
    }

    // CF-3 on the server's rules (QA on 85e1875): Y's repotting schedule reaches sync_write after Z's deletion,
    // the server records its refusal and the answer is lost. After one 식물 되살리기 the resend gets that recorded
    // refusal; it is from before the plant came back, so the schedule goes again as a new request.
    @Test
    fun aRefusalWhoseAnswerWasLostDoesNotComeBackAfterThePlantIsBack() {
        val (email, token, userA) = newAccount("care-lost")
        val today = java.time.LocalDate.now().toEpochDay()
        val z = Device(otherDeviceFile).also { devices += it }
        val y = Device(deviceFile).also { devices += it }
        runBlocking {
            val plantY = yChangesAPlantZDeleted(z, y, email, userA, mapOf(CareType.FERTILIZING to 30))
            CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.REPOTTING, 365, today + 100))
            y.writes.clear()
            y.loseAnswerOf = "repotting_schedules"
            assertEquals(2, y.queue.send(userA))
            assertEquals(listOf("repotting_schedules"), y.writes.toList())
            assertEquals("refused, not written", 0, LocalSupabase.ownRows(token).live("repotting_schedules").size)
            assertEquals(
                "the recorded refusal, then the schedule as a new request",
                listOf("plants", "repotting_schedules", "repotting_schedules", "fertilizing_schedules"),
                yBringsThePlantBack(y, plantY, userA),
            )
        }
        bothHaveTheSchedules(token, z, y, userA, repotting = 365)
    }

    // A schedule the server deleted together with the plant, changed on Y offline while the plant's conflict
    // waits: after one 식물 되살리기 it goes on the version Y knew, with no conflict of the schedule (the
    // deletion and the return changed none of its values, so its content_version is the same).
    @Test
    fun aScheduleChangedOfflineBeforeThePickGoesWithNoConflictAfterThePlantIsBack() {
        val (email, token, userA) = newAccount("care-edit")
        val today = java.time.LocalDate.now().toEpochDay()
        val z = Device(otherDeviceFile).also { devices += it }
        val y = Device(deviceFile).also { devices += it }
        runBlocking {
            val plantY = yChangesAPlantZDeleted(z, y, email, userA, mapOf(CareType.FERTILIZING to 30, CareType.REPOTTING to 365))
            CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.REPOTTING, 730, today + 100)) // offline: not sent
            assertEquals(listOf("plants", "repotting_schedules", "fertilizing_schedules"), yBringsThePlantBack(y, plantY, userA))
        }
        bothHaveTheSchedules(token, z, y, userA, repotting = 730)
    }

    // CF-3 on the server's rules (QA on af642f1): Y's repotting write of 365 is written and its answer is lost;
    // Z gets it and deletes the plant. Y's fertilizing change meets the deletion while the 365 waits for its
    // retry, then Y changes the schedule to 730 and brings the plant back once. The resend gets its recorded
    // answer (applied, the version before the deletion) and nothing is written twice; the 730 then goes
    // on that version with no conflict, as the server's next version.
    @Test
    fun aScheduleChangedAgainAfterAWriteWhoseAnswerWasLostGoesAfterThePlantIsBack() {
        val (email, token, userA) = newAccount("care-applied")
        val today = java.time.LocalDate.now().toEpochDay()
        val z = Device(otherDeviceFile).also { devices += it }
        val y = Device(deviceFile).also { devices += it }
        val written = runBlocking {
            z.signIn(email, userA)
            y.signIn(email, userA)
            val plantZ = PlantRepository(z.db).add("몬스테라", "거실")
            CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, CareType.FERTILIZING, 30, today))
            assertEquals(0, z.queue.send(userA))
            y.queue.pull(userA)
            val plantY = PlantRepository(y.db).getAll().single().id
            CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.REPOTTING, 365, today + 100))
            y.loseAnswerOf = "repotting_schedules"
            assertEquals(1, y.queue.send(userA))
            val written = LocalSupabase.ownRows(token).live("repotting_schedules").single()
            assertEquals("written, answer lost", 365, written.getInt("interval_days"))
            z.queue.pull(userA)
            assertTrue(PlantRepository(z.db).delete(plantZ.id) is PlantDeleteResult.Deleted)
            assertEquals(0, z.queue.send(userA))

            CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.FERTILIZING, 45, today))
            assertEquals("the 365 waits for its retry", 2, y.queue.send(userA, early = false))
            CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.REPOTTING, 730, today + 100))
            assertEquals(
                "the 365 again (its recorded answer), then the 730",
                listOf("plants", "repotting_schedules", "repotting_schedules", "fertilizing_schedules"),
                yBringsThePlantBack(y, plantY, userA),
            )
            written.getLong("server_version")
        }
        bothHaveTheSchedules(token, z, y, userA, repotting = 730)
        assertEquals(
            "deleted, brought back, changed",
            written + 3,
            LocalSupabase.ownRows(token).live("repotting_schedules").single().getLong("server_version"),
        )
    }

    /** When Y changes the repotting schedule, what became of that request, and another device's change: the shared CareReviveTableTest's rows. */
    private enum class Edit { BEFORE_REVIVE, AFTER_REVIVE }

    private enum class Delivery { UNSENT, DROPPED, ANSWERED, LOST, WRITTEN_LOST }

    private enum class Other { NONE, BEFORE_DELETE, AFTER_REVIVE }

    /** Who picks 식물 되살리기: Y, or a third device R while Y is away with its change. */
    private enum class Reviver { Y, OTHER }

    private data class Case(
        val edit: Edit,
        val delivery: Delivery,
        val other: Other,
        val existing: Boolean = true,
        val againTo: Int? = null,
        val plantFailsOnce: Boolean = false,
        val reviver: Reviver = Reviver.Y,
        val qa: String = "",
    ) {
        val mine get() = againTo ?: 365
        val othersIsNewer get() = other != Other.NONE && delivery == Delivery.WRITTEN_LOST && againTo == null
        val asked get() = other != Other.NONE && !othersIsNewer
        val final get() = if (othersIsNewer) 500 else mine
        val writes get() = 3 + (if (other != Other.NONE) 1 else 0) + (if (againTo != null) 1 else 0)

        override fun toString() = "edit $edit · $delivery · other $other" + (if (existing) "" else " · new schedule") +
            (againTo?.let { " · again to $it" } ?: "") + (if (plantFailsOnce) " · plant 503 once" else "") +
            (if (reviver == Reviver.OTHER) " · brought back by another device" else "") + (if (qa.isEmpty()) "" else " ($qa)")
    }

    private val cases: List<Case> = buildList {
        for (other in Other.entries) {
            for (delivery in Delivery.entries) {
                val qa = when {
                    other == Other.NONE && delivery == Delivery.UNSENT -> "QA R2 85e1875: existing schedule changed offline while the conflict waits"
                    other == Other.NONE && delivery == Delivery.DROPPED -> "QA R4 ccde539"
                    other == Other.AFTER_REVIVE && delivery == Delivery.DROPPED -> "QA R4 guard: another device's change stays CF-1"
                    other == Other.NONE && delivery == Delivery.WRITTEN_LOST -> "QA R2 85e1875 guard: written once"
                    else -> ""
                }
                add(Case(Edit.BEFORE_REVIVE, delivery, other, qa = qa))
            }
            for (delivery in listOf(Delivery.DROPPED, Delivery.ANSWERED, Delivery.LOST)) add(Case(Edit.AFTER_REVIVE, delivery, other))
        }
        add(Case(Edit.BEFORE_REVIVE, Delivery.WRITTEN_LOST, Other.NONE, againTo = 730, qa = "QA R3 af642f1"))
        add(Case(Edit.BEFORE_REVIVE, Delivery.WRITTEN_LOST, Other.AFTER_REVIVE, againTo = 730, qa = "QA R3 guard: another device's change stays CF-1"))
        add(Case(Edit.BEFORE_REVIVE, Delivery.UNSENT, Other.NONE, existing = false, plantFailsOnce = true, qa = "QA R1 d61b180"))
        add(Case(Edit.BEFORE_REVIVE, Delivery.DROPPED, Other.NONE, existing = false))
        add(Case(Edit.BEFORE_REVIVE, Delivery.ANSWERED, Other.NONE, existing = false))
        add(Case(Edit.BEFORE_REVIVE, Delivery.LOST, Other.NONE, existing = false, qa = "QA R2 85e1875: refusal lost"))
        for (other in Other.entries) {
            for (delivery in Delivery.entries) {
                val qa = when {
                    other == Other.NONE && delivery == Delivery.UNSENT -> "QA R5 43081c3: no other device changed the schedule"
                    other != Other.NONE && delivery == Delivery.UNSENT -> "QA R5 guard: another device's change stays CF-1"
                    else -> ""
                }
                add(Case(Edit.BEFORE_REVIVE, delivery, other, reviver = Reviver.OTHER, qa = qa))
            }
        }
        add(Case(Edit.BEFORE_REVIVE, Delivery.WRITTEN_LOST, Other.NONE, againTo = 730, reviver = Reviver.OTHER))
        add(Case(Edit.BEFORE_REVIVE, Delivery.UNSENT, Other.NONE, existing = false, reviver = Reviver.OTHER))
    }

    // CF-3 on the server's rules, every way Y's repotting change can stand when the plant Z deleted comes
    // back, brought back by Y or by a third device R while Y is away (docs/sync-conflicts.md). Each case
    // ends with the server and every device holding the same values at the version the case's writes
    // give, after exactly the questions it should ask, and nothing waiting. Another device's change after
    // the return is Z's own: the moment Y's plant write is answered, or after R's return before Y is back.
    @Test
    fun everyWayAScheduleChangeCanStandWhenThePlantComesBackEndsTheSameEverywhere() {
        val failures = cases.mapNotNull { case ->
            devices.forEach { it.close() }
            devices.clear()
            context.deleteDatabase(deviceFile.absolutePath)
            context.deleteDatabase(otherDeviceFile.absolutePath)
            context.deleteDatabase(thirdDeviceFile.absolutePath)
            try {
                runCase(case)
                println("revive case PASS: $case")
                null
            } catch (e: Throwable) {
                println("revive case FAIL: $case: $e")
                "$case: $e"
            }
        }
        assertEquals(47, cases.size)
        assertEquals("${failures.size} of ${cases.size} cases failed", emptyList<String>(), failures)
    }

    private fun runCase(case: Case) {
        val (email, token, userA) = newAccount("care-revive")
        val today = java.time.LocalDate.now().toEpochDay()
        val z = Device(otherDeviceFile).also { devices += it }
        val y = Device(deviceFile).also { devices += it }
        val r = if (case.reviver == Reviver.OTHER) Device(thirdDeviceFile).also { devices += it } else null
        fun repotting() = LocalSupabase.ownRows(token).live("repotting_schedules")
        runBlocking {
            z.signIn(email, userA)
            y.signIn(email, userA)
            r?.signIn(email, userA)
            val plantZ = PlantRepository(z.db).add("몬스테라", "거실")
            CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, CareType.FERTILIZING, 30, today))
            if (case.existing) CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, CareType.REPOTTING, 180, today + 100))
            assertEquals(0, z.queue.send(userA))
            y.queue.pull(userA)
            r?.queue?.pull(userA)
            val plantY = PlantRepository(y.db).getAll().single().id
            val start = if (case.existing) repotting().single().getLong("server_version") else 0L
            val before = case.edit == Edit.BEFORE_REVIVE
            suspend fun yChanges(value: Int) = CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.REPOTTING, value, today + 100))

            // Y's change before the plant is deleted on the server.
            if (before && case.delivery == Delivery.DROPPED) {
                yChanges(365)
                y.dropNextOf = "repotting_schedules"
                assertEquals(1, y.queue.send(userA))
            }
            if (before && case.delivery == Delivery.WRITTEN_LOST) {
                yChanges(365)
                y.loseAnswerOf = "repotting_schedules"
                assertEquals(1, y.queue.send(userA))
                assertEquals(365, repotting().single().getInt("interval_days"))
            }

            // Z changes the schedule (or not) and deletes the plant, knowing everything the server has.
            z.queue.pull(userA)
            if (case.other == Other.BEFORE_DELETE) {
                CareRepository(z.db).saveSchedule(CareSchedule(plantZ.id, CareType.REPOTTING, 500, today + 100))
                assertEquals(0, z.queue.send(userA))
            }
            assertTrue(PlantRepository(z.db).delete(plantZ.id) is PlantDeleteResult.Deleted)
            assertEquals(0, z.queue.send(userA))

            // Y's change after the deletion, then Y's fertilizing change meets it; a change waiting for its retry stays.
            if (before && case.delivery == Delivery.ANSWERED) {
                yChanges(365)
                assertEquals(1, y.queue.send(userA, early = false))
            }
            if (before && case.delivery == Delivery.LOST) {
                yChanges(365)
                y.loseAnswerOf = "repotting_schedules"
                assertEquals(1, y.queue.send(userA, early = false))
            }
            if (r == null) {
                CareRepository(y.db).saveSchedule(CareSchedule(plantY, CareType.FERTILIZING, 45, today))
                y.queue.send(userA, early = false)
            }
            if (before && case.delivery == Delivery.UNSENT) yChanges(365)
            case.againTo?.let { yChanges(it) }

            if (r == null) {
                val conflict = DeleteConflicts(y.db).forPlant(plantY).single()
                assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
                assertEquals(emptyList<String>(), DeleteConflicts(y.db).resolve(conflict, DeleteChoice.KEEP))
                var zFailed: Throwable? = null
                if (case.other == Other.AFTER_REVIVE) {
                    y.afterPlantWrite = {
                        // Runs on Y's HTTP thread: never throw there.
                        runCatching {
                            runBlocking {
                                z.queue.pull(userA)
                                val back = PlantRepository(z.db).getAll().single()
                                CareRepository(z.db).saveSchedule(CareSchedule(back.id, CareType.REPOTTING, 500, today + 100))
                                check(z.queue.send(userA) == 0) { "Z's 500 did not go" }
                            }
                        }.onFailure { zFailed = it }
                    }
                }
                if (case.plantFailsOnce) {
                    y.writes.clear()
                    y.plantWritesFail = true
                    y.queue.send(userA)
                    y.queue.send(userA, early = false)
                    assertEquals("nothing under the plant before it", emptyList<String>(), y.writes.toList())
                    y.plantWritesFail = false
                }
                y.queue.send(userA)
                zFailed?.let { throw AssertionError("Z's change after the return", it) }
            } else {
                // R's fertilizing change meets the deletion and R brings the plant back; Y is away meanwhile.
                val plantR = PlantRepository(r.db).getAll().single().id
                CareRepository(r.db).saveSchedule(CareSchedule(plantR, CareType.FERTILIZING, 45, today))
                r.queue.send(userA)
                val conflict = DeleteConflicts(r.db).forPlant(plantR).single()
                assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, conflict.kind)
                assertEquals(emptyList<String>(), DeleteConflicts(r.db).resolve(conflict, DeleteChoice.KEEP))
                assertEquals(0, r.queue.send(userA))
                if (case.existing) {
                    val back = if (case.other == Other.BEFORE_DELETE) 500 else if (case.delivery == Delivery.WRITTEN_LOST) 365 else 180
                    assertEquals("the schedule R's return brought back", back, repotting().single().getInt("interval_days"))
                }
                if (case.other == Other.AFTER_REVIVE) {
                    z.queue.pull(userA)
                    val back = PlantRepository(z.db).getAll().single()
                    CareRepository(z.db).saveSchedule(CareSchedule(back.id, CareType.REPOTTING, 500, today + 100))
                    assertEquals(0, z.queue.send(userA))
                }
                // Y is back: it reads the server, then sends. A refusal it was shown before takes its own pick.
                y.queue.pull(userA)
                if (case.delivery == Delivery.ANSWERED) {
                    val shown = DeleteConflicts(y.db).forPlant(plantY).single()
                    assertEquals(DeleteConflictKind.CHANGED_DELETED_PLANT, shown.kind)
                    assertEquals(emptyList<String>(), DeleteConflicts(y.db).resolve(shown, DeleteChoice.KEEP))
                }
                y.queue.send(userA)
            }
            assertEquals("no second pick", emptyList<Any>(), DeleteConflicts(y.db).forPlant(plantY))

            // Y's change after the plant is back.
            if (!before) {
                yChanges(365)
                when (case.delivery) {
                    Delivery.DROPPED -> {
                        y.dropNextOf = "repotting_schedules"
                        assertEquals(1, y.queue.send(userA))
                    }
                    Delivery.LOST -> {
                        y.loseAnswerOf = "repotting_schedules"
                        assertEquals(1, y.queue.send(userA))
                    }
                    else -> Unit
                }
                y.queue.send(userA)
            }

            if (case.asked) {
                val asked = SyncConflicts(y.db).forPlant(plantY).single()
                assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, case.mine, today + 100), asked.mine)
                assertEquals(RecordValues.CareScheduleValues(CareType.REPOTTING, 500, today + 100), asked.theirs)
                assertEquals("nothing written before the pick", 500, repotting().single().getInt("interval_days"))
                assertTrue(SyncConflicts(y.db).resolve(asked, ConflictChoice.MINE))
                y.queue.send(userA)
            }
            assertEquals("no edit conflict left", emptyList<Any>(), SyncConflicts(y.db).forPlant(plantY))
            assertEquals("no deletion conflict left", emptyList<Any>(), DeleteConflicts(y.db).forPlant(plantY))
            assertEquals("nothing waits on Y", 0, y.queue.count(userA))

            val server = LocalSupabase.ownRows(token)
            val schedule = server.live("repotting_schedules").single()
            assertEquals("the server's repotting", case.final, schedule.getInt("interval_days"))
            assertEquals("the server's repotting version", if (case.existing) start + case.writes else 1L, schedule.getLong("server_version"))
            assertEquals(45, server.live("fertilizing_schedules").single().getInt("interval_days"))
            assertEquals(1, server.live("plants").size)

            y.queue.pull(userA)
            z.queue.pull(userA)
            val zPlant = PlantRepository(z.db).getAll().single()
            assertEquals("Z's repotting", case.final, CareRepository(z.db).scheduleFor(zPlant.id, CareType.REPOTTING)?.intervalDays)
            assertEquals("Y's repotting", case.final, CareRepository(y.db).scheduleFor(plantY, CareType.REPOTTING)?.intervalDays)
            assertEquals(45, CareRepository(y.db).scheduleFor(plantY, CareType.FERTILIZING)?.intervalDays)
            assertEquals(45, CareRepository(z.db).scheduleFor(zPlant.id, CareType.FERTILIZING)?.intervalDays)
            assertEquals("nothing waits on either device", 0, y.queue.count(userA) + z.queue.count(userA))
            if (r != null) {
                r.queue.pull(userA)
                val rPlant = PlantRepository(r.db).getAll().single()
                assertEquals("R's repotting", case.final, CareRepository(r.db).scheduleFor(rPlant.id, CareType.REPOTTING)?.intervalDays)
                assertEquals(45, CareRepository(r.db).scheduleFor(rPlant.id, CareType.FERTILIZING)?.intervalDays)
                assertEquals("nothing waits on R", 0, r.queue.count(userA))
            }
        }
    }
}
