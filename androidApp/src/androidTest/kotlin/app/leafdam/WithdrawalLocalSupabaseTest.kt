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
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.deletedMessage
import app.leafdam.ui.withdrawProblemMessage
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Immediate account deletion against the local Supabase (docs/withdrawal.md): the app is device X,
 * plain HTTP calls with their own session are device Y of the same account.
 *
 * * Y deletes the account while X holds an unsent plant (TW-1..TW-3, CF-6): X's next request is
 *   refused, X cannot refresh, finds out the account was deleted, says "계정이 삭제되었습니다" and
 *   removes the account's records from the device; the unsent plant never reaches the server. Y had
 *   uploaded a photo, so the deletion finished only after photos, records and the user (TW-4).
 * * X deletes the account in the app: a wrong password or no connection deletes nothing; with the
 *   password again it is deleted, and Y's next request is refused at once (TW-1).
 *
 * Needs server settings in the build; scripts/e2e_local.sh provides them and fails on a skip.
 */
class WithdrawalLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedEngine = LeafdamEnvironment.httpEngine

    /** The app's REST requests and their answers: (path, HTTP status). */
    private val answered = CopyOnWriteArrayList<Pair<String, Int>>()

    /** The app's requests get no answer, while the test's own calls (device Y) still reach the server. */
    @Volatile
    private var appOffline = false

    private val recordingEngine = OkHttp.create {
        addInterceptor(
            Interceptor { chain ->
                if (appOffline) throw IOException("the app is offline")
                val response = chain.proceed(chain.request())
                answered += chain.request().url.encodedPath to response.code
                response
            },
        )
    }

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        appOffline = false
        wipe()
        LeafdamEnvironment.serverConfig = ServerConfig(LocalSupabase.api, LocalSupabase.anonKey)
        LeafdamEnvironment.httpEngine = recordingEngine
    }

    @After
    fun cleanUp() {
        appOffline = false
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

    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        scenario = ActivityScenario.launch(MainActivity::class.java)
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

    /** A button's label is merged into the button's node, so it is read from the merged tree. */
    private fun awaitButton(tag: String, label: String) {
        val labels = { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") } }
        try {
            compose.waitUntil(20_000) { label in labels() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$tag: expected '$label', found ${labels()}", e)
        }
    }

    private fun userIdOf(token: String): String =
        JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")

    /** A new account signed in on the app (X); returns (email, user id). */
    private fun signedInApp(prefix: String): Pair<String, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        LocalSupabase.signUpConfirmed(email, password)
        val userId = userIdOf(LocalSupabase.accessToken(email, password))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        signIn(email)
        compose.waitUntil(20_000) { activePartition() == Partition.Account(userId) }
        return email to userId
    }

    private fun signIn(email: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
    }

    private fun activePartition(): Partition = runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() }

    /** Adds a plant on the app; returns once its line is shown (synced or waiting). */
    private fun addPlant(name: String, id: Long) {
        tap("add-plant")
        type("plant-name", name)
        tap("save")
        awaitTag("plant-item-$id")
    }

    /** Uploads a photo object to the account's folder with [token], as device Y. */
    private fun uploadPhoto(token: String, userId: String): Int {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/growth-photos/$userId/${UUID.randomUUID()}").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "image/jpeg")
        connection.outputStream.use { it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)) }
        return connection.responseCode.also { connection.disconnect() }
    }

    private fun readOwnRows(token: String) = LocalSupabase.http("POST", "${LocalSupabase.api}/rest/v1/rpc/read_own_rows", "{}", bearer = token)

    private fun deleteAccount(token: String) = LocalSupabase.http("POST", "${LocalSupabase.api}/functions/v1/delete-account", "{}", bearer = token)

    @Test
    fun anotherDeviceDeletingTheAccountEndsThisOneAndItsUnsentPlantNeverReachesTheServer() {
        val (email, userId) = signedInApp("tw2")
        val account = ReauthAccount(userId, email)
        addPlant("몬스테라", 1)
        compose.waitUntil(30_000) { localRowsOf(context, userId).second == 0 }
        val y = LocalSupabase.accessToken(email, password)
        assertEquals(1, LocalSupabase.ownRows(y).getJSONArray("plants").length())
        assertEquals("Y uploads a photo", 200, uploadPhoto(y, userId))

        // X adds a plant while its requests get no answer: it waits on the device.
        appOffline = true
        addPlant("스투키", 2)
        awaitTag("sync-plant-2")

        // Y deletes the account; the photo goes first, then the records, then the user (TW-4).
        val (status, answer) = deleteAccount(y)
        assertEquals(answer, 200, status)
        assertEquals("deleted", JSONObject(answer).getString("status"))

        // X is back online: its first request is refused, it cannot refresh and learns the account is gone.
        val before = answered.size
        appOffline = false
        awaitText("account-deleted-notice", deletedMessage(account), 90_000)
        val refused = answered.drop(before).filter { it.second == 401 }
        assertTrue("X's request was refused for its session: ${answered.drop(before)}", refused.any { it.first.startsWith("/rest/v1/rpc/") })
        assertTrue("nothing of X was written after the deletion", answered.drop(before).none { it.first.endsWith("/rpc/sync_write") && it.second == 200 })
        compose.waitUntil(10_000) { localRowsOf(context, userId) == (0 to 0) }
        assertEquals(Partition.Guest, activePartition())
        awaitTag("plants-empty")

        // TW-1: Y's own token is refused too, and nobody signs in to the account any more.
        val (yStatus, yAnswer) = readOwnRows(y)
        assertEquals(401, yStatus)
        assertTrue(yAnswer, "account_deleted" in yAnswer)
        val (signInStatus, _) = LocalSupabase.http("POST", "${LocalSupabase.api}/auth/v1/token?grant_type=password", """{"email":"$email","password":"$password"}""")
        assertEquals(400, signInStatus)

        tap("deleted-ack")
        awaitButton("open-account", "로그인 · 가입")
        restart()
        awaitButton("open-account", "로그인 · 가입")
        awaitTag("plants-empty")

        // AC-11, TW-3: the address signs up again as a new account, and nothing came back with it.
        LocalSupabase.signUpConfirmed(email, password)
        val again = LocalSupabase.accessToken(email, password)
        assertTrue(userIdOf(again) != userId)
        val rows = LocalSupabase.ownRows(again)
        rows.keys().forEach { table -> assertEquals("$table of the new account", 0, rows.getJSONArray(table).length()) }
        signIn(email)
        awaitText("account-summary", "로그인: $email")
        awaitTag("plants-empty")
    }

    @Test
    fun deletingInTheAppNeedsThePasswordAgainAndRefusesTheOtherDeviceAtOnce() {
        val (email, userId) = signedInApp("withdraw")
        addPlant("몬스테라", 1)
        compose.waitUntil(30_000) { localRowsOf(context, userId).second == 0 }
        val y = LocalSupabase.accessToken(email, password)

        tap("open-account")
        tap("withdraw-open")
        type("withdraw-password", "wrong-$password")
        tap("withdraw-confirm")
        awaitText("account-message", withdrawProblemMessage(AuthProblem.WrongCredentials, email))
        assertEquals("a wrong password deletes nothing", 200, readOwnRows(y).first)

        appOffline = true
        type("withdraw-password", password)
        tap("withdraw-confirm")
        awaitText("account-message", withdrawProblemMessage(AuthProblem.Network, email))
        appOffline = false
        assertEquals("no connection deletes nothing", 1, LocalSupabase.ownRows(y).getJSONArray("plants").length())
        assertEquals(1, localRowsOf(context, userId).first)

        type("withdraw-password", password)
        tap("withdraw-confirm")
        awaitText("account-deleted", deletedMessage(ReauthAccount(userId, email)), 30_000)
        assertTrue(answered.any { it == "/functions/v1/delete-account" to 200 })

        // TW-1: Y's first request after the deletion is refused, writes included (TW-3).
        val (status, answer) = readOwnRows(y)
        assertEquals(401, status)
        assertTrue(answer, "account_deleted" in answer)
        val write = LocalSupabase.http(
            "POST", "${LocalSupabase.api}/rest/v1/rpc/sync_write",
            """{"request_id":"${UUID.randomUUID()}","table_name":"plants","op":"upsert","base_version":null,""" +
                """"row_data":{"id":"${UUID.randomUUID()}","user_id":"$userId","name":"늦은 식물"}}""",
            bearer = y,
        )
        assertEquals(write.second, 401, write.first)
        assertTrue("Y cannot upload a photo any more", uploadPhoto(y, userId) !in 200..299)
        compose.waitUntil(10_000) { localRowsOf(context, userId) == (0 to 0) }

        tap("deleted-ack")
        awaitButton("open-account", "로그인 · 가입")
        awaitTag("plants-empty")
        signIn(email)
        awaitText("account-message", authProblemMessage(AuthProblem.WrongCredentials, "로그인"))
    }
}
