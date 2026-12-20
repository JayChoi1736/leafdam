package app.leafdam

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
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
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.confirmationSentMessage
import app.leafdam.ui.reauthMessage
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.postgrest
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The real app against the local Supabase (docs/auth-client.md): sign-up, confirming the address from
 * the local Mailpit inbox, sign-in, restoring the session after a restart, sign-out, and signing in
 * again after the server revoked the session (another account is refused there first). Needs server
 * settings in the build; without them it is skipped. scripts/auth_e2e_local.sh builds with the running
 * stack's settings, runs only this class and fails if it was skipped.
 */
class AuthLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val api = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val anonKey = BuildConfig.SUPABASE_ANON_KEY
    private val mailpit = (InstrumentationRegistry.getArguments().getString("mailpitUrl") ?: "http://10.0.2.2:54324").trimEnd('/')
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/auth_e2e_local.sh)", api.isNotBlank() && anonKey.isNotBlank())
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        LeafdamEnvironment.serverConfig = ServerConfig(api, anonKey) // no Google client: email only
        wipe()
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
    }

    private fun wipe() {
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        context.deleteDatabase(LEAFDAM_DATABASE_FILE)
        File(context.filesDir, SECRET_STORE_DIR).deleteRecursively()
    }

    private fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** Closes the activity, the database and the account client, then opens them again from storage. */
    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        launch()
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun awaitText(tag: String, expected: String) {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") == expected
            }
        }
    }

    private fun addPlant(name: String) {
        awaitTextOrTag("add-plant")
        tap("add-plant")
        type("plant-name", name)
        tap("save")
        awaitTextOrTag("plant-item-1")
    }

    private fun awaitTextOrTag(tag: String) {
        compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun http(method: String, url: String, body: String? = null, bearer: String? = null): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("apikey", anonKey)
        bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        val text = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        connection.disconnect()
        return status to text
    }

    /** Opens the confirmation link from the local Mailpit inbox, as the user would from their mail app. */
    private fun confirmFromMail(email: String) {
        val query = URLEncoder.encode("to:$email", "UTF-8")
        var link: String? = null
        repeat(80) {
            if (link != null) return@repeat
            val messages = JSONObject(http("GET", "$mailpit/api/v1/search?query=$query").second).getJSONArray("messages")
            if (messages.length() > 0) {
                val text = JSONObject(http("GET", "$mailpit/api/v1/message/${messages.getJSONObject(0).getString("ID")}").second).getString("Text")
                link = Regex("https?://\\S+?(/auth/v1/verify\\?\\S+)").find(text)?.groupValues?.get(1)
            } else {
                Thread.sleep(250)
            }
        }
        val path = requireNotNull(link) { "no confirmation mail for $email in Mailpit" }
        // The mail links to the host's 127.0.0.1; the emulator reaches the same server at the build's address.
        val (status, _) = http("GET", api + path)
        assertTrue("confirmation link answered $status", status in 300..399)
    }

    private fun storedSession(): JSONObject? = runBlocking { KeystoreSecretStore(context).read("session") }?.let(::JSONObject)

    private fun signUpAndConfirm(email: String) {
        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-up")
        awaitText("account-message", confirmationSentMessage(email))

        // Before the mail is confirmed the server refuses the sign-in.
        tap("sign-in")
        awaitText("account-message", authProblemMessage(AuthProblem.EmailNotConfirmed, "로그인"))
        confirmFromMail(email)
    }

    @Test
    fun signUpSignInRestartRestoresTheSessionThenSignOut() {
        val email = "app-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        launch()
        addPlant("몬스테라")
        signUpAndConfirm(email)

        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.onNodeWithTag("plant-item-1").assertExists()

        // The session is in the encrypted store only, and the server accepts it.
        val refreshToken = storedSession()!!.getString("refresh_token")
        val onDisk = File(context.filesDir, "$SECRET_STORE_DIR/session.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("the token is not stored in plain text", onDisk.contains(refreshToken))
        runBlocking { LeafdamEnvironment.accounts(context)!!.supabase.postgrest.rpc("read_own_rows") }

        restart()
        awaitText("account-summary", "로그인: $email")
        compose.onNodeWithTag("plant-item-1").assertExists()
        val restored = LeafdamEnvironment.accounts(context)!!
        runBlocking { restored.supabase.postgrest.rpc("read_own_rows") } // the restored session works on the server

        tap("open-account")
        compose.onNodeWithTag("account-email").assertTextEquals("로그인한 계정: $email")
        tap("sign-out")
        awaitText("account-message", MESSAGE_SIGNED_OUT)
        compose.onNodeWithTag("sign-in").assertExists()
        assertNull("no session after sign-out", storedSession())
        assertNull("no re-auth notice after a chosen sign-out", runBlocking { KeystoreSecretStore(context).read("reauth") })
        val (status, answer) = http("POST", "$api/auth/v1/token?grant_type=refresh_token", """{"refresh_token":"$refreshToken"}""")
        assertEquals("the server refuses the signed-out session's refresh token: $answer", 400, status)

        restart()
        awaitTextOrTag("plants-empty") // A's plant is kept for A, out of sight while signed out
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        compose.onNodeWithTag("open-account").assertTextEquals("로그인 · 가입")

        tap("open-account")
        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        awaitTextOrTag("plant-item-1")
    }

    /**
     * Two real accounts on one device (ACC-05, docs/account-partition.md): each sees only its own
     * plants, including after the other signed in and out in between and after a restart.
     */
    @Test
    fun twoAccountsOnOneDeviceNeverSeeEachOthersPlants() {
        val emailA = "a-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        val emailB = "b-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        for (email in listOf(emailA, emailB)) {
            assertEquals(200, http("POST", "$api/auth/v1/signup", """{"email":"$email","password":"$password"}""").first)
            confirmFromMail(email)
        }
        fun signIn(email: String) {
            tap("open-account")
            type("account-email-input", email)
            type("account-password", password)
            tap("sign-in")
            awaitText("account-summary", "로그인: $email")
            val userId = storedSession()!!.getJSONObject("user").getString("id")
            compose.waitUntil(20_000) {
                runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == Partition.Account(userId)
            }
        }
        fun signOut() {
            tap("open-account")
            tap("sign-out")
            awaitText("account-message", MESSAGE_SIGNED_OUT)
            tap("back")
            awaitTextOrTag("plants-empty")
        }

        launch()
        signIn(emailA)
        addPlant("몬스테라")
        val userA = storedSession()!!.getJSONObject("user").getString("id")
        signOut()

        signIn(emailB)
        awaitTextOrTag("plants-empty")
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        tap("add-plant")
        type("plant-name", "스투키")
        tap("save")
        awaitTextOrTag("plant-item-2")
        val userB = storedSession()!!.getJSONObject("user").getString("id")
        assertFalse("two different accounts", userA == userB)
        signOut()

        signIn(emailA)
        awaitTextOrTag("plant-item-1")
        compose.onNodeWithTag("plant-item-2").assertDoesNotExist()
        restart()
        awaitText("account-summary", "로그인: $emailA")
        awaitTextOrTag("plant-item-1")
        compose.onNodeWithTag("plant-item-2").assertDoesNotExist()
    }

    @Test
    fun aSessionRevokedOnTheServerAsksToSignInAgainAndKeepsRecords() {
        val email = "revoked-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        launch()
        addPlant("스투키")
        signUpAndConfirm(email)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        val userId = storedSession()!!.getJSONObject("user").getString("id")

        // Another device of the same user signs out everywhere: the server revokes this device's session too.
        val (signedIn, other) = http("POST", "$api/auth/v1/token?grant_type=password", """{"email":"$email","password":"$password"}""")
        assertEquals(200, signedIn)
        assertEquals(204, http("POST", "$api/auth/v1/logout?scope=global", bearer = JSONObject(other).getString("access_token")).first)

        // An hour later the access token has expired, so the next start must refresh it.
        val expired = storedSession()!!.put("expiresAt", "2020-01-01T00:00:00Z").toString()
        runBlocking { KeystoreSecretStore(context).write("session", expired) }
        restart()
        val account = ReauthAccount(userId, email)
        awaitText("reauth-notice", reauthMessage(account))
        compose.onNodeWithTag("plant-item-1").assertExists()

        tap("open-account")
        compose.onNodeWithTag("reauth-message").assertTextEquals(reauthMessage(account))
        compose.onNodeWithTag("account-email-input").assertTextEquals(email)
        compose.onNodeWithTag("sign-up").assertDoesNotExist()

        // Another confirmed account on this screen is refused: its session is never stored, used or shown (ACC-02).
        val otherEmail = "other-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        assertEquals(200, http("POST", "$api/auth/v1/signup", """{"email":"$otherEmail","password":"$password"}""").first)
        confirmFromMail(otherEmail)
        type("account-email-input", otherEmail)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-message", authProblemMessage(AuthProblem.OtherAccount, "로그인", account))
        compose.onNodeWithTag("reauth-message").assertTextEquals(reauthMessage(account))
        compose.onNodeWithTag("sign-out").assertDoesNotExist()
        assertNull("the other account's session is never stored", storedSession())
        assertEquals("$userId\n$email", runBlocking { KeystoreSecretStore(context).read("reauth") })
        assertNull(LeafdamEnvironment.accounts(context)!!.supabase.auth.currentSessionOrNull())

        type("account-email-input", email)
        type("account-password", password)
        tap("sign-in")
        awaitText("account-summary", "로그인: $email")
        compose.onNodeWithTag("reauth-notice").assertDoesNotExist()
        compose.onNodeWithTag("plant-item-1").assertExists()
    }
}
