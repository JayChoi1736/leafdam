package app.leafdam

import android.net.ConnectivityManager
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.PlantRepository
import app.leafdam.data.PullResult
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.cycleSuggestions
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Cycle suggestions between two devices of one account on the local Supabase (docs/care-suggestions.md).
 * Device X is the app on the emulator, its clock fixed to 2027-01-12 08:00 in Seoul (winter); device Y is a
 * second client inside the test with its own Room file, session and change queue. X has a plant with
 * watering every 7 days due today, fertilizing every 30 days due in 5 and repotting every 12 days due in 1.
 * Rejecting a suggestion leaves X's schedules and the server's rows exactly as they were and gives Y nothing; approving the
 * three suggestions writes each schedule once on the server (version 2), Y pulls exactly those
 * schedules and holds what X holds, after which the same rules suggest nothing on Y. Needs server settings in the build;
 * scripts/e2e_local.sh provides them and fails on a skip.
 */
class SuggestionLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine
    private val deviceFile = context.getDatabasePath("suggestion-e2e-device-y.db")
    private val devices = mutableListOf<Device>()

    private val startOfDay = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds() // 2027-01-12 08:00 in Seoul
    private var realStart = 0L

    private fun day(iso: String) = LocalDate.parse(iso).toEpochDays()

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
        private val engine = OkHttp.create { }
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
        // 2027-01-12 08:00 in Seoul at the start and moving with real time, so the queue's retry delays still pass.
        realStart = System.currentTimeMillis()
        LeafdamEnvironment.clock = AppClock({ startOfDay + (System.currentTimeMillis() - realStart) }, { TimeZone.of("Asia/Seoul") })
    }

    @After
    fun cleanUp() {
        airplaneMode(false)
        scenario?.close()
        devices.forEach { it.close() }
        devices.clear()
        wipe()
        runBlocking { WateringReminders.sync(context) } // empty store: cancels this test's alarms
        context.deleteSharedPreferences(WateringReminders.PREFS_NAME)
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.httpEngine = savedEngine
        LeafdamEnvironment.clock = AppClock.System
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

    private fun setCare(type: String, interval: Int, nextDue: String) {
        compose.tap("edit-care-$type")
        compose.saveSchedule(interval, day(nextDue))
        compose.awaitText("detail-care-interval-$type", "${interval}일마다", 20_000)
    }

    /** What the server holds for one schedule row. */
    private data class ServerSchedule(val intervalDays: Int, val nextDueOn: String, val serverVersion: Long)

    private val scheduleTables = listOf("watering_schedules", "fertilizing_schedules", "repotting_schedules")

    /** The one live row of each schedule table (null: none), keyed by table. */
    private fun serverSchedules(token: String): Map<String, ServerSchedule?> {
        val rows = LocalSupabase.ownRows(token)
        return scheduleTables.associateWith { table ->
            rows.live(table).singleOrNull()?.let { ServerSchedule(it.getInt("interval_days"), it.getString("next_due_on"), it.getLong("server_version")) }
        }
    }

    /** Every row of the three schedule tables exactly as the server sends them, deleted ones included. */
    private fun serverScheduleRows(token: String): Map<String, String> {
        val rows = LocalSupabase.ownRows(token)
        return scheduleTables.associateWith { rows.getJSONArray(it).toString() }
    }

    private fun awaitServer(token: String, expected: Map<String, ServerSchedule?>) {
        try {
            compose.waitUntil(60_000) { serverSchedules(token) == expected }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("server schedules: expected $expected, found ${serverSchedules(token)}", e)
        }
    }

    private val start = mapOf(
        "watering_schedules" to ServerSchedule(7, "2027-01-12", 1),
        "fertilizing_schedules" to ServerSchedule(30, "2027-01-17", 1),
        "repotting_schedules" to ServerSchedule(12, "2027-01-13", 1),
    )

    private val nothing = PullResult(written = 0, removed = 0, heldBack = 0, droppedPhotoIds = emptyList())

    /** X: signs in as a fresh account and makes the plant with the three schedules; they reach the server. Returns (email, token, user id). */
    private fun accountWithThePlant(): Triple<String, String, String> {
        val account = newAccount("suggest")
        val (email, token, userId) = account
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.signInAs(email, password, userId)
        compose.addPlant("몬스테라")
        compose.setWatering(1, 7, day("2027-01-12"))
        compose.awaitText("detail-interval", "7일마다", 20_000)
        setCare("fertilizing", 30, "2027-01-17")
        setCare("repotting", 12, "2027-01-13")
        awaitServer(token, start)
        listOf("sync-detail-plant", "sync-schedule", "sync-care-schedule-fertilizing", "sync-care-schedule-repotting")
            .forEach { compose.awaitGone(it, 60_000) }
        assertEquals("nothing waits on X", 0, runBlocking { LeafdamEnvironment.changeQueue(context)!!.count(userId) })
        return account
    }

    /** The device's Room holds exactly these three schedules of its one plant. */
    private fun assertDeviceHas(db: LeafdamDatabase, watering: WateringSchedule?, care: List<CareSchedule>) {
        runBlocking {
            assertEquals(listOfNotNull(watering), WateringScheduleRepository(db).getAll())
            assertEquals(care, CareRepository(db).schedules().sortedBy { it.type })
        }
    }

    /** X's Room: the app's one plant and its schedules, as [assertDeviceHas] reads them with X's plant id. */
    private fun assertXHas(watering: WateringSchedule, care: List<CareSchedule>) {
        val db = LeafdamEnvironment.database(context)
        val plant = runBlocking { PlantRepository(db).getAll().single().id }
        assertDeviceHas(db, watering.copy(plantId = plant), care.map { it.copy(plantId = plant) })
    }

    @Test
    fun rejectingASuggestionChangesNothingOnTheServerOrAnotherDevice() {
        val (email, token, userA) = accountWithThePlant()
        val y = Device(deviceFile).also { devices += it }
        val plant = runBlocking {
            y.signIn(email, userA)
            assertEquals(PullResult(written = 4, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userA))
            PlantRepository(y.db).getAll().single().id
        }
        val yStart = listOf(
            CareSchedule(plant, CareType.FERTILIZING, 30, day("2027-01-17")),
            CareSchedule(plant, CareType.REPOTTING, 12, day("2027-01-13")),
        )
        assertDeviceHas(y.db, WateringSchedule(plant, 7, day("2027-01-12")), yStart)
        val rowsBefore = serverScheduleRows(token)

        // X rejects the watering suggestion.
        compose.askSuggestions("wet")
        compose.awaitText("suggestion-change-watering", "이전 7일마다, 변경 후 10일마다", 20_000)
        compose.awaitText("suggestion-next-watering", "이전 1월 12일 (화), 변경 후 1월 15일 (금)", 20_000)
        compose.tap("suggestion-reject-watering")
        compose.awaitText("snackbar", "물주기 일정은 그대로 뒀어요.", 20_000)
        compose.awaitGone("suggestion-change-watering", 20_000)
        assertEquals("a rejection queues nothing", 0, runBlocking { LeafdamEnvironment.changeQueue(context)!!.count(userA) })

        // X syncs (leaves and returns, which sends what waits and then reads the server), and keeps all three schedules.
        compose.tap("back")
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        compose.awaitText("detail-interval", "7일마다", 20_000)
        compose.awaitText("detail-next-due", "오늘 물주기", 20_000)
        Thread.sleep(3_000) // a round that would send something has gone by
        assertEquals(0, runBlocking { LeafdamEnvironment.changeQueue(context)!!.count(userA) })
        assertXHas(WateringSchedule(plant, 7, day("2027-01-12")), yStart)

        // The server's rows are byte for byte what they were; Y pulls nothing and keeps its schedules.
        assertEquals(rowsBefore, serverScheduleRows(token))
        assertEquals(start, serverSchedules(token))
        runBlocking { assertEquals(nothing, y.queue.pull(userA)) }
        assertDeviceHas(y.db, WateringSchedule(plant, 7, day("2027-01-12")), yStart)
    }

    @Test
    fun approvedSuggestionsReachTheServerOnceAndAnotherDevice() {
        val (email, token, userA) = accountWithThePlant()
        val y = Device(deviceFile).also { devices += it }
        val plant = runBlocking {
            y.signIn(email, userA)
            assertEquals(PullResult(written = 4, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userA))
            PlantRepository(y.db).getAll().single().id
        }

        // X approves the fertilizing suggestion: winter, 30 -> 60 days.
        compose.askSuggestions("wet")
        compose.awaitText("suggestion-change-fertilizing", "이전 30일마다, 변경 후 60일마다", 20_000)
        compose.awaitText("suggestion-next-fertilizing", "이전 1월 17일 (일), 변경 후 2월 16일 (화)", 20_000)
        compose.tap("suggestion-approve-fertilizing")
        compose.awaitText("snackbar", "비료 간격을 60일로 바꿨어요. 다음 예정일은 2월 16일이에요.", 20_000)

        // Then the watering suggestion on the reopened screen: wet soil on the due day, 7 -> 10 days.
        compose.tap("back")
        compose.askSuggestions("wet")
        compose.awaitText("suggestion-change-watering", "이전 7일마다, 변경 후 10일마다", 20_000)
        compose.awaitText("suggestion-next-watering", "이전 1월 12일 (화), 변경 후 1월 15일 (금)", 20_000)
        compose.awaitGone("suggestion-change-fertilizing", 20_000)
        compose.tap("suggestion-approve-watering")
        compose.awaitText("snackbar", "물주기 간격을 10일로 바꿨어요. 다음 예정일은 1월 15일이에요.", 20_000)

        // And the repotting suggestion: compacted soil, 12 -> 9 days, due today.
        compose.tap("back")
        compose.askSuggestions("compacted")
        compose.awaitText("suggestion-change-repotting", "이전 12일마다, 변경 후 9일마다", 20_000)
        compose.awaitText("suggestion-next-repotting", "이전 1월 13일 (수), 변경 후 1월 12일 (화)", 20_000)
        compose.tap("suggestion-approve-repotting")
        compose.awaitText("snackbar", "분갈이 간격을 9일로 바꿨어요. 다음 예정일은 1월 12일이에요.", 20_000)

        // Each schedule was written once: version 2 with the approved values.
        awaitServer(
            token,
            mapOf(
                "watering_schedules" to ServerSchedule(10, "2027-01-15", 2),
                "fertilizing_schedules" to ServerSchedule(60, "2027-02-16", 2),
                "repotting_schedules" to ServerSchedule(9, "2027-01-12", 2),
            ),
        )
        compose.tap("back")
        listOf("sync-schedule", "sync-care-schedule-fertilizing", "sync-care-schedule-repotting").forEach { compose.awaitGone(it, 60_000) }
        assertEquals("nothing waits on X", 0, runBlocking { LeafdamEnvironment.changeQueue(context)!!.count(userA) })

        // Y pulls the three schedules and nothing else, and holds what X holds; the rules suggest nothing more for moist soil there.
        val expectedCare = listOf(
            CareSchedule(plant, CareType.FERTILIZING, 60, day("2027-02-16")),
            CareSchedule(plant, CareType.REPOTTING, 9, day("2027-01-12")),
        )
        runBlocking {
            assertEquals(PullResult(written = 3, removed = 0, heldBack = 0, droppedPhotoIds = emptyList()), y.queue.pull(userA))
            assertEquals(nothing, y.queue.pull(userA))
        }
        val wateringY = WateringSchedule(plant, 10, day("2027-01-15"))
        assertDeviceHas(y.db, wateringY, expectedCare)
        assertXHas(wateringY, expectedCare)
        runBlocking {
            assertEquals(
                emptyList<Any>(),
                cycleSuggestions(
                    day("2027-01-12"),
                    SoilState.MOIST,
                    wateringY,
                    WateringRepository(y.db).historyFor(plant),
                    expectedCare,
                    CareRepository(y.db).historyFor(plant),
                ),
            )
        }
    }
}
