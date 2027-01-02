package app.leafdam

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.LocalSupabase.anonKey
import app.leafdam.LocalSupabase.api
import app.leafdam.LocalSupabase.confirmFromMail
import app.leafdam.LocalSupabase.http
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.data.Partition
import app.leafdam.ui.KEPT_LOCAL
import app.leafdam.ui.MESSAGE_CONFIRMATION_SENT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.reauthMessage
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.postgrest
import java.io.File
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

/** The local server answers slower than the fakes, and slower still on a busy host. */
private const val WAIT = 20_000L

/**
 * The real app against the local Supabase (docs/auth-client.md): sign-up, confirming the address from
 * the local Mailpit inbox, sign-in, restoring the session after a restart, sign-out, and signing in
 * again after the server revoked the session (another account is refused there first). Needs server
 * settings in the build; without them it is skipped. scripts/e2e_local.sh builds with the running
 * stack's settings, runs the local-server classes and fails if one was skipped.
 */
class AuthLocalSupabaseTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val password = "local-only-${UUID.randomUUID().toString().take(8)}"
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig

    @Before
    fun freshInstallWithServer() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue("build has email sign-up off (scripts/e2e_local.sh turns it on)", BuildConfig.EMAIL_SIGN_UP)
        LeafdamEnvironment.serverConfig = ServerConfig(api, anonKey, emailSignUp = BuildConfig.EMAIL_SIGN_UP) // no Google client: email only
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

    private fun awaitOnPlants(tag: String) {
        compose.openTab(Tab.PLANTS)
        compose.awaitTag(tag, WAIT)
    }

    private fun storedSession(): JSONObject? = runBlocking { KeystoreSecretStore(context).read("session") }?.let(::JSONObject)

    /** Signs in as [email] with what the account screen holds and waits until the device shows that account's partition. */
    private fun signInAs(email: String) {
        compose.submitSignIn(WAIT)
        val account = Partition.Account(storedSession()!!.getJSONObject("user").getString("id"))
        compose.waitUntil(WAIT) { runBlocking { AccountPartitions(LeafdamEnvironment.database(context)).active() } == account }
        compose.awaitSignedIn(email, WAIT)
    }

    private fun signUpAndConfirm(email: String) {
        compose.openAccount(WAIT)
        compose.typeAccount(email, password)
        compose.tap("mode-sign-up")
        compose.tap("sign-up")
        compose.awaitText("account-message", MESSAGE_CONFIRMATION_SENT, WAIT)
        compose.awaitText("account-message-email", email, WAIT)
        compose.tap("go-sign-in")

        // Before the mail is confirmed the server refuses the sign-in.
        compose.tap("sign-in")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.EmailNotConfirmed, "로그인"), WAIT)
        confirmFromMail(email)
    }

    @Test
    fun signUpSignInRestartRestoresTheSessionThenSignOut() {
        val email = "app-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        launch()
        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1", WAIT)
        signUpAndConfirm(email)

        signInAs(email)
        awaitOnPlants("plant-item-1")

        // The session is in the encrypted store only, and the server accepts it.
        val refreshToken = storedSession()!!.getString("refresh_token")
        val onDisk = File(context.filesDir, "$SECRET_STORE_DIR/session.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("the token is not stored in plain text", onDisk.contains(refreshToken))
        runBlocking { LeafdamEnvironment.accounts(context)!!.supabase.postgrest.rpc("read_own_rows") }

        restart()
        compose.awaitSignedIn(email, WAIT)
        awaitOnPlants("plant-item-1")
        val restored = LeafdamEnvironment.accounts(context)!!
        runBlocking { restored.supabase.postgrest.rpc("read_own_rows") } // the restored session works on the server

        compose.openAccount(WAIT)
        compose.onNodeWithTag("account-email").assertTextEquals(email)
        compose.tap("sign-out")
        compose.awaitText("account-message", MESSAGE_SIGNED_OUT, WAIT)
        compose.onNodeWithTag("go-sign-in").assertExists()
        assertNull("no session after sign-out", storedSession())
        assertNull("no re-auth notice after a chosen sign-out", runBlocking { KeystoreSecretStore(context).read("reauth") })
        val (status, answer) = http("POST", "$api/auth/v1/token?grant_type=refresh_token", """{"refresh_token":"$refreshToken"}""")
        assertEquals("the server refuses the signed-out session's refresh token: $answer", 400, status)

        restart()
        awaitOnPlants("plants-empty") // A's plant is kept for A, out of sight while signed out
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        compose.awaitSignedOut(WAIT)

        compose.openAccount(WAIT)
        compose.typeAccount(email, password)
        signInAs(email)
        awaitOnPlants("plant-item-1")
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
            compose.openAccount(WAIT)
            compose.typeAccount(email, password)
            signInAs(email)
        }
        fun signOut() {
            compose.openAccount(WAIT)
            compose.tap("sign-out")
            compose.awaitText("account-message", MESSAGE_SIGNED_OUT, WAIT)
            compose.tap("back")
            compose.awaitSignedOut(WAIT)
            awaitOnPlants("plants-empty")
        }

        launch()
        signIn(emailA)
        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1", WAIT)
        val userA = storedSession()!!.getJSONObject("user").getString("id")
        signOut()

        signIn(emailB)
        awaitOnPlants("plants-empty")
        compose.onNodeWithTag("plant-item-1").assertDoesNotExist()
        compose.addPlant("스투키")
        compose.awaitTag("plant-item-2", WAIT)
        val userB = storedSession()!!.getJSONObject("user").getString("id")
        assertFalse("two different accounts", userA == userB)
        signOut()

        signIn(emailA)
        awaitOnPlants("plant-item-1")
        compose.onNodeWithTag("plant-item-2").assertDoesNotExist()
        restart()
        compose.awaitSignedIn(emailA, WAIT)
        awaitOnPlants("plant-item-1")
        compose.onNodeWithTag("plant-item-2").assertDoesNotExist()
    }

    @Test
    fun aSessionRevokedOnTheServerAsksToSignInAgainAndKeepsRecords() {
        val email = "revoked-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        launch()
        compose.addPlant("스투키")
        compose.awaitTag("plant-item-1", WAIT)
        signUpAndConfirm(email)
        signInAs(email)
        val userId = storedSession()!!.getJSONObject("user").getString("id")
        val endedSession = storedSession()!!.getString("access_token").split('.')[1].let { payload ->
            JSONObject(String(android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING))).getString("session_id")
        }

        // Another device of the same user signs out everywhere: the server revokes this device's session too.
        val (signedIn, other) = http("POST", "$api/auth/v1/token?grant_type=password", """{"email":"$email","password":"$password"}""")
        assertEquals(200, signedIn)
        assertEquals(204, http("POST", "$api/auth/v1/logout?scope=global", bearer = JSONObject(other).getString("access_token")).first)

        // An hour later the access token has expired, so the next start must refresh it.
        val expired = storedSession()!!.put("expiresAt", "2020-01-01T00:00:00Z").toString()
        runBlocking { KeystoreSecretStore(context).write("session", expired) }
        restart()
        val account = ReauthAccount(userId, email)
        compose.awaitText("reauth-notice", reauthMessage(account), WAIT)
        compose.awaitText("reauth-notice-email", email, WAIT)
        awaitOnPlants("plant-item-1")

        compose.openTab(Tab.TODAY)
        compose.tap("open-account")
        compose.awaitText("reauth-message", "이 계정의 비밀번호를 다시 입력해 주세요. $KEPT_LOCAL", WAIT)
        compose.awaitText("reauth-message-email", email)
        compose.onNodeWithTag("account-email-input").assertDoesNotExist()
        compose.onNodeWithTag("change-way").assertDoesNotExist()

        // Another confirmed account is refused meanwhile: its session is never stored, used or shown (ACC-02).
        val otherEmail = "other-${UUID.randomUUID().toString().take(8)}@leafdam.test"
        assertEquals(200, http("POST", "$api/auth/v1/signup", """{"email":"$otherEmail","password":"$password"}""").first)
        confirmFromMail(otherEmail)
        assertEquals(AuthOutcome.Failed(AuthProblem.OtherAccount), runBlocking { LeafdamEnvironment.accounts(context)!!.signIn(otherEmail, password) })
        compose.awaitText("reauth-message-email", email)
        compose.onNodeWithTag("sign-out").assertDoesNotExist()
        assertNull("the other account's session is never stored", storedSession())
        // The marker names the account, how it signs in and the ended session, which the app asked the server about (docs/withdrawal.md).
        assertEquals("$userId\n$email\n$endedSession\nPassword", runBlocking { KeystoreSecretStore(context).read("reauth") })
        assertNull(LeafdamEnvironment.accounts(context)!!.supabase.auth.currentSessionOrNull())

        // The account screen was opened from 오늘, so signing in leads back there.
        compose.type("account-password", password)
        compose.submitSignIn(WAIT)
        compose.awaitTag("today-date", WAIT)
        compose.awaitGone("reauth-notice", WAIT)
        compose.awaitSignedIn(email, WAIT)
        compose.onNodeWithTag("reauth-notice").assertDoesNotExist()
        awaitOnPlants("plant-item-1")
    }
}
