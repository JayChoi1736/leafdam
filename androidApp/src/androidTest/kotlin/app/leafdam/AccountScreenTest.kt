package app.leafdam

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.auth.ServerConfig
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import app.leafdam.ui.ERROR_EMAIL
import app.leafdam.ui.ERROR_PASSWORD
import app.leafdam.ui.authProblemMessage
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The account screens without a server: settings switch the entry and the Google button, and a
 * failed sign-in or sign-up keeps local records and what was typed (I-5, docs/auth-client.md).
 */
class AccountScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val savedConfig = LeafdamEnvironment.serverConfig
    private val savedGoogle = LeafdamEnvironment.googleSignIn

    /** Nothing listens on port 9 of the emulator, so every request fails like a lost connection. */
    private val unreachable = ServerConfig("http://127.0.0.1:9", "test-anon-key")

    @Before
    fun freshInstall() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        wipe()
    }

    @After
    fun cleanUp() {
        scenario?.close()
        wipe()
        LeafdamEnvironment.serverConfig = savedConfig
        LeafdamEnvironment.googleSignIn = savedGoogle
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

    /** Closes the activity, the database and the account client, then opens them again. */
    private fun restart() {
        scenario?.close()
        LeafdamEnvironment.closeAccounts()
        LeafdamEnvironment.closeDatabase()
        launch()
    }

    @Test
    fun withoutServerSettingsThereIsNoAccountEntry() {
        LeafdamEnvironment.serverConfig = ServerConfig("", "")
        launch()
        compose.openTab(Tab.SETTINGS)
        compose.awaitTag("theme-mode")
        compose.onNodeWithTag("open-account").assertDoesNotExist()
    }

    @Test
    fun aFailedSignInOrSignUpKeepsLocalRecordsAndWhatWasTyped() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1")
        compose.awaitSignedOut()
        compose.openAccount()

        compose.typeAccount("plant@leafdam", "12345")
        compose.tap("sign-in")
        compose.onNodeWithTag("account-email-input-error").assertTextEquals(ERROR_EMAIL)
        compose.onNodeWithTag("account-password-error").assertTextEquals(ERROR_PASSWORD)
        compose.onNodeWithTag("account-message").assertDoesNotExist()

        compose.typeAccount("plant@leafdam.test", "123456")
        compose.tap("sign-in")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.Network, "로그인"))
        compose.onNodeWithTag("account-email-input").assertTextEquals("plant@leafdam.test")

        compose.tap("mode-sign-up")
        compose.onNodeWithTag("account-email-input").assertTextEquals("plant@leafdam.test")
        compose.tap("sign-up")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.Network, "가입"))

        compose.tap("back")
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plant-item-1")
        restart()
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plant-item-1")
        compose.awaitSignedOut()
        assertEquals(emptyList<String>(), File(context.filesDir, SECRET_STORE_DIR).list()?.toList().orEmpty())
    }

    @Test
    fun anErrorComesWithTheButtonAndStaysUntilTheValueIsRight() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        compose.openAccount()
        for (button in listOf("sign-in", "sign-up")) {
            compose.tap("mode-$button")
            compose.typeAccount("leaf", "12")
            compose.onNodeWithTag("account-email-input-error").assertDoesNotExist()
            compose.onNodeWithTag("account-password-error").assertDoesNotExist()
            compose.tap(button)

            compose.type("account-email-input", "leaf@")
            compose.onNodeWithTag("account-email-input-error").assertTextEquals(ERROR_EMAIL)
            compose.type("account-email-input", "leaf@example.com")
            compose.onNodeWithTag("account-email-input-error").assertDoesNotExist()

            compose.type("account-password", "12345")
            compose.onNodeWithTag("account-password-error").assertTextEquals(ERROR_PASSWORD)
            compose.type("account-password", "123456")
            compose.onNodeWithTag("account-password-error").assertDoesNotExist()
        }

        // Signing in and signing up ask for the same, so what is wrong for one is wrong for the other.
        compose.typeAccount("leaf", "12")
        compose.tap("sign-up")
        compose.tap("mode-sign-in")
        compose.onNodeWithTag("account-email-input-error").assertTextEquals(ERROR_EMAIL)
        compose.onNodeWithTag("account-password-error").assertTextEquals(ERROR_PASSWORD)
    }

    @Test
    fun googleButtonNeedsAClientIdAndCancelingChangesNothing() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        compose.openAccount()
        compose.awaitTag("sign-in")
        compose.onNodeWithTag("google-sign-in").assertDoesNotExist()

        var asked = 0
        LeafdamEnvironment.serverConfig = unreachable.copy(googleWebClientId = "1234-test.apps.googleusercontent.com")
        LeafdamEnvironment.googleSignIn = { activity, clientId ->
            GoogleCredentials(activity, clientId, getCredential = { _, _ ->
                asked++
                throw GetCredentialCancellationException()
            })
        }
        restart()
        compose.openAccount()
        compose.tap("google-sign-in")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.GoogleCanceled, "Google 로그인"))
        assertEquals(1, asked)
        compose.onNodeWithTag("sign-in").assertExists()
    }
}
