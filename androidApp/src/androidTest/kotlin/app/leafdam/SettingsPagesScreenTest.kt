package app.leafdam

import android.app.Activity
import android.app.Instrumentation
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.room.useWriterConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRepository
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.PlantRepository
import app.leafdam.data.RecordedDate
import app.leafdam.data.SyncState
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.ui.EMPTY_VALUE
import app.leafdam.ui.conflictsLeftMessage
import app.leafdam.ui.interruptedMessage
import app.leafdam.ui.syncLabel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val USER = "11111111-1111-1111-1111-111111111111"
private const val EMAIL = "leaf@example.com"
private const val PASSWORD = "local-only-pw"

/** The pages behind the rows of 설정 that are not about signing in, the backup or the withdrawal. */
class SettingsPagesScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val saved = Triple(LeafdamEnvironment.serverConfig, LeafdamEnvironment.httpEngine, LeafdamEnvironment.unsentChanges)

    /** Counts what the queue holds and sends nothing. */
    private val held = object : UnsentChanges {
        override suspend fun count(userId: String) = countRows(context, "SELECT COUNT(*) FROM sync_queue WHERE user_id = '$userId'")

        override suspend fun send(userId: String) = count(userId)
    }

    /** Holds the answer to a sign-in back until it completes. */
    @Volatile
    private var tokenGate: CompletableDeferred<Unit>? = null

    private val fakeServer = MockEngine { request ->
        if (!request.url.encodedPath.endsWith("/token")) error("unexpected request ${request.url}")
        tokenGate?.await()
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val token = listOf("""{"alg":"HS256","typ":"JWT"}""", """{"sub":"$USER","role":"authenticated"}""")
            .joinToString(".") { encoder.encodeToString(it.toByteArray()) } + ".c2ln"
        respond(
            """{"access_token":"$token","token_type":"bearer","expires_in":3600,"refresh_token":"refresh",""" +
                """"user":{"id":"$USER","aud":"authenticated","role":"authenticated","email":"$EMAIL"}}""",
            HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    @Before
    fun freshInstall() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig("http://127.0.0.1:54321", "test-anon-key")
        LeafdamEnvironment.httpEngine = fakeServer
        LeafdamEnvironment.unsentChanges = held
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        LeafdamEnvironment.serverConfig = saved.first
        LeafdamEnvironment.httpEngine = saved.second
        LeafdamEnvironment.unsentChanges = saved.third
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
        File(context.filesDir, "growth-photos").deleteRecursively()
    }

    private fun sql(statement: String) = runBlocking {
        LeafdamEnvironment.database(context).useWriterConnection { connection -> connection.usePrepared(statement) { it.step() } }
        LeafdamEnvironment.database(context).invalidationTracker.refreshAsync()
    }

    @Test
    fun theSyncPageLeadsToSignInThenSaysWhatWaitsAndToThePlantToCheck() {
        compose.openTab(Tab.SETTINGS)
        compose.awaitText("sync-summary", "다른 기기와 기록을 맞춰요")
        compose.tap("open-sync")
        compose.awaitText("account-needed", "기록이 이 기기에만 있어요")
        compose.tap("open-account")
        compose.awaitTag("sign-in")
        compose.signInAs(EMAIL, PASSWORD, USER)
        compose.awaitText("sync-summary", "보낼 기록이 없어요")

        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1")
        compose.openTab(Tab.SETTINGS)
        compose.awaitText("sync-summary", "아직 보내지 않은 기록 1건")
        compose.tap("open-sync")
        compose.awaitText("sync-state", "아직 보내지 않은 기록이 1건 있어요")
        compose.awaitText("sync-state-text", "이 기기에 저장했어요. 인터넷에 연결되면 자동으로 보내요.")
        compose.onNodeWithTag("sync-check-1").assertDoesNotExist()

        // Another device renamed the plant first: only the user can say which name stays.
        sql(
            "UPDATE sync_queue SET state = 'conflict', answer = '{\"status\":\"conflict\",\"server_version\":2," +
                "\"row\":{\"name\":\"거실 몬스테라\",\"location\":null}}' WHERE table_name = 'plants' AND local_id = '1'",
        )
        compose.awaitText("sync-state", "확인이 필요한 기록이 1건 있어요")

        // It cannot be sent before signing out either: the way out leads to the pick, not to the connection.
        compose.openAccount()
        compose.tap("sign-out")
        compose.awaitText("account-message", conflictsLeftMessage(1))
        assertFalse(compose.isShown("sync-then-sign-out"))
        compose.tap("sign-out-conflicts")
        compose.awaitConflict(mine = listOf("이름", "몬스테라"), theirs = listOf("이름", "거실 몬스테라"))
        compose.tap("back")
        compose.awaitTag("account-email")
        compose.tap("back")

        compose.tap("open-sync")
        compose.awaitText("sync-check-1", "몬스테라")
        compose.tap("sync-check-1")
        compose.settleConflict("take-theirs")

        // The pick leads back to the page, which has nothing left to say.
        compose.awaitText("sync-state", "보낼 기록이 없어요")
        compose.awaitGone("sync-check-1")
        compose.tap("back")
        compose.awaitText("sync-summary", "보낼 기록이 없어요")
        compose.openTab(Tab.PLANTS)
        compose.awaitText("plant-item-1", "거실 몬스테라")
    }

    /** The same change on both devices leaves nothing to compare: one card, and one button that ends it. */
    @Test
    fun theSameChangeOnBothDevicesIsConfirmedNotPicked() {
        compose.signInAs(EMAIL, PASSWORD, USER)
        compose.addPlant("몬스테라")
        sql(
            "UPDATE sync_queue SET state = 'conflict', answer = '{\"status\":\"conflict\",\"server_version\":2," +
                "\"row\":{\"name\":\"몬스테라\",\"location\":null}}' WHERE table_name = 'plants' AND local_id = '1'",
        )
        compose.openTab(Tab.SETTINGS)
        compose.tap("open-sync")
        compose.tap("sync-check-1")
        compose.awaitText("conflict-title", "두 기기의 내용이 같아요")
        assertEquals(listOf("두 기기", "이름", "몬스테라", "장소", EMPTY_VALUE), compose.textsOf("conflict-same"))
        assertFalse(compose.isShown("conflict-theirs"))
        compose.tap("conflict-apply")
        compose.awaitText("sync-state", "아직 보내지 않은 기록이 1건 있어요")
        compose.awaitGone("sync-check-1")
    }

    /** A plant to check is known by its newest photo, or by the drawing that is its own without one. */
    @Test
    fun thePlantsToCheckAreShownWithTheirOwnPictures() {
        compose.signInAs(EMAIL, PASSWORD, USER)
        val png = ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(Bitmap.CompressFormat.PNG, 100, out)
        }.toByteArray()
        runBlocking {
            val database = LeafdamEnvironment.database(context)
            val plants = listOf("몬스테라", "스투키", "고무나무").map { PlantRepository(database).add(it, null) }
            val photo = GrowthPhoto("p-1", "content://media/external/images/media/1", "image/png", png.size.toLong(), 1)
            GrowthRepository(database).save("g-1", plants.first().id, 20_000, "새 잎", photo, 1)
            assertTrue(AndroidGrowthPhotos(context).store("p-1", png))
        }
        sql(
            "UPDATE sync_queue SET state = 'conflict', answer = '{\"status\":\"conflict\",\"server_version\":2," +
                "\"row\":{\"name\":\"거실 식물\",\"location\":null}}' WHERE table_name = 'plants'",
        )
        compose.tap("open-sync")

        // The picture is the first thing of a row; the names beside it differ anyway.
        fun picture(plantId: Int): Bitmap {
            val row = compose.node("sync-check-$plantId").captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
            val side = (40 * context.resources.displayMetrics.density).toInt()
            return Bitmap.createBitmap(row, 0, (row.height - side) / 2, side, side)
        }
        compose.waitUntil("the photo of plant 1", 20_000) { picture(1).let { it.getPixel(it.width / 2, it.height / 2) } == Color.RED }
        assertFalse("plants 2 and 3 look the same", picture(2).sameAs(picture(3)))
    }

    /** One watering the server refused, and its plant, which still goes out by itself. */
    private fun aRefusedWateringOfAWaitingPlant() {
        compose.signInAs(EMAIL, PASSWORD, USER)
        runBlocking {
            val database = LeafdamEnvironment.database(context)
            val plant = PlantRepository(database).add("몬스테라", null)
            val watered = WateringEvent("w-1", plant.id, WateringEventKind.COMPLETED, 1_700_000_000_000, RecordedDate.Fixed(19_676, "Asia/Seoul"))
            assertTrue(WateringRepository(database).record(watered))
        }
        sql("UPDATE sync_queue SET state = 'rejected' WHERE table_name = 'care_events'")
    }

    @Test
    fun aRefusedRecordIsNotAmongThoseThatGoOutByThemselves() {
        aRefusedWateringOfAWaitingPlant()
        val refused = "자동으로 다시 보내지 않아요. 아래에서 식물을 눌러 이유를 확인해 주세요."
        fun awaitPage(text: String) {
            compose.waitUntil("the page says '$text'", 20_000) { compose.textsOf("sync-state-text") == listOf(text) }
            assertEquals(listOf("보내지 못한 기록이 1건 있어요"), compose.textsOf("sync-state"))
        }
        compose.awaitText("sync-summary", "보내지 못한 기록 1건 · 보낼 기록 1건")
        compose.tap("open-sync")
        awaitPage("$refused 아직 보내지 않은 기록 1건은 인터넷에 연결되면 자동으로 보내요.")

        sql("DELETE FROM sync_queue WHERE table_name = 'plants'") // the plant went out
        awaitPage(refused)
        compose.tap("back")
        compose.waitUntil("only the refused record is left", 20_000) { compose.textsOf("sync-summary") == listOf("보내지 못한 기록 1건") }
    }

    /** What was recorded about a plant stands in its history, and so does why the server refused it. */
    @Test
    fun aRefusedRecordLeadsToItsReasonInTheHistory() {
        aRefusedWateringOfAWaitingPlant()
        compose.tap("open-sync")
        compose.awaitText("sync-check-1", "보내지 못한 기록 1건")
        compose.tap("sync-check-1")
        compose.awaitText("sync-history-0", syncLabel(SyncState.REJECTED))
        compose.tap("back")
        compose.awaitTag("sync-state")
    }

    @Test
    fun theNotificationSwitchShowsWhatAndroidSaysAndOpensItsSettings() {
        compose.openTab(Tab.SETTINGS)
        assertTrue(WateringReminders.canPost(context))
        assertEquals(listOf("물주기 알림이 켜져 있어요"), compose.textsOf("notification-state"))
        compose.tap("notification-settings")
        val opened = Instrumentation.ActivityMonitor(
            IntentFilter(Settings.ACTION_APP_NOTIFICATION_SETTINGS),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            true,
        )
        instrumentation.addMonitor(opened)
        try {
            compose.tap("notification-switch")
            compose.waitUntil("the app's notification settings were opened", 10_000) { opened.hits == 1 }
            compose.onNodeWithTag("notification-switch").assertIsOn() // nothing changed there
            compose.tap("open-notification-settings")
            compose.waitUntil("they were opened by the button, too", 10_000) { opened.hits == 2 }
        } finally {
            instrumentation.removeMonitor(opened)
        }
    }

    @Test
    fun theAppPageShowsTheInstalledVersionAndEveryLicenceInFull() {
        compose.openTab(Tab.SETTINGS)
        compose.tap("open-about")
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        compose.awaitText("app-version", "앱 버전 $installed")
        compose.tap("open-licenses")
        val words = mapOf(
            "license-ofl" to "SIL OPEN FONT LICENSE",
            "license-ofl_google" to "SIL OPEN FONT LICENSE",
            "license-apache" to "END OF TERMS AND CONDITIONS",
            "license-mit" to "THE SOFTWARE IS PROVIDED \"AS IS\"",
            "license-sqlite" to "dedicated to the public domain",
            "license-android_sdk" to "https://developer.android.com/studio/terms.html",
        )
        for ((license, part) in words) {
            compose.tap(license)
            compose.awaitText("license-text", part)
            assertTrue("$license says what it covers", compose.textsOf("license-covers").single().isNotBlank())
            compose.tap("sheet-close")
            compose.awaitGone("license-text")
        }
    }

    /** A password is typed again after a rotation; what is not secret stays. */
    @Test
    fun aRotationKeepsTheEmailAndDropsThePassword() {
        // The sign-up choice is one of the things kept, so this build has it.
        scenario!!.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.serverConfig = LeafdamEnvironment.serverConfig.copy(emailSignUp = true)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.openAccount()
        compose.tap("mode-sign-up")
        compose.typeAccount(EMAIL, PASSWORD)
        scenario!!.recreate()
        compose.awaitText("account-email-input", EMAIL)
        assertTrue(compose.isShown("sign-up"))
        val typed = compose.onNodeWithTag("account-password").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
        assertEquals("", typed)
    }

    /** A request ends with its activity, for example when the phone turns dark: the new screen says so where to go on. */
    @Test
    fun aSignInCutOffByARotationSaysSoUnderThePassword() {
        val gate = CompletableDeferred<Unit>().also { tokenGate = it }
        compose.openAccount()
        compose.typeAccount(EMAIL, PASSWORD)
        compose.tap("sign-in")
        compose.awaitText("sign-in", "로그인하는 중")
        scenario!!.recreate()
        compose.awaitText("account-password-error", interruptedMessage("로그인"))
        compose.onNodeWithTag("account-password").assertIsFocused()
        compose.awaitText("account-email-input", EMAIL)
        gate.complete(Unit)
        tokenGate = null

        compose.type("account-password", PASSWORD)
        compose.awaitGone("account-password-error")
        compose.submitSignIn()
        compose.awaitSignedIn(EMAIL)
    }
}
