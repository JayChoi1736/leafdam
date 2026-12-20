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

    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun type(tag: String, text: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(text)
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Waits until the account screen's message reads [expected]. */
    private fun awaitMessage(expected: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("account-message").fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") == expected
            }
        }
    }

    private fun addPlant(name: String) {
        awaitTag("add-plant")
        tap("add-plant")
        type("plant-name", name)
        tap("save")
        awaitTag("plant-item-1")
    }

    @Test
    fun withoutServerSettingsThereIsNoAccountEntry() {
        LeafdamEnvironment.serverConfig = ServerConfig("", "")
        launch()
        awaitTag("add-plant")
        compose.onNodeWithTag("open-account").assertDoesNotExist()
    }

    @Test
    fun aFailedSignInOrSignUpKeepsLocalRecordsAndWhatWasTyped() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        addPlant("몬스테라")
        compose.onNodeWithTag("open-account").assertTextEquals("로그인 · 가입")
        tap("open-account")

        type("account-email-input", "plant@leafdam")
        type("account-password", "12345")
        tap("sign-in")
        compose.onNodeWithTag("account-email-input-error").assertTextEquals(ERROR_EMAIL)
        compose.onNodeWithTag("account-password-error").assertTextEquals(ERROR_PASSWORD)
        compose.onNodeWithTag("account-message").assertDoesNotExist()

        type("account-email-input", "plant@leafdam.test")
        type("account-password", "123456")
        tap("sign-in")
        awaitMessage(authProblemMessage(AuthProblem.Network, "로그인"))
        compose.onNodeWithTag("account-email-input").assertTextEquals("plant@leafdam.test")

        tap("sign-up")
        awaitMessage(authProblemMessage(AuthProblem.Network, "가입"))

        tap("back")
        compose.onNodeWithTag("plant-item-1").assertExists()
        restart()
        awaitTag("plant-item-1")
        compose.onNodeWithTag("open-account").assertTextEquals("로그인 · 가입")
        assertEquals(emptyList<String>(), File(context.filesDir, SECRET_STORE_DIR).list()?.toList().orEmpty())
    }

    @Test
    fun googleButtonNeedsAClientIdAndCancelingChangesNothing() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        awaitTag("open-account")
        tap("open-account")
        awaitTag("sign-in")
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
        awaitTag("open-account")
        tap("open-account")
        tap("google-sign-in")
        awaitMessage(authProblemMessage(AuthProblem.GoogleCanceled, "Google 로그인"))
        assertEquals(1, asked)
        compose.onNodeWithTag("sign-in").assertExists()
    }
}
