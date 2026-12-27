package app.leafdam

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.NoCredentialException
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val CLIENT_ID = "1234-test.apps.googleusercontent.com"

/**
 * The account screens without a server: the build's settings switch the entry, Google and email
 * sign-up, and a failed sign-in or sign-up keeps local records and what was typed (I-5,
 * docs/auth-client.md).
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

    private fun storedSecrets() = File(context.filesDir, SECRET_STORE_DIR).list()?.toList().orEmpty()

    private fun keyboardOpen(): Boolean {
        var open = false
        scenario!!.onActivity { open = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        return open
    }

    private fun screenTexts(): List<String> {
        compose.waitForIdle()
        return compose.onAllNodes(SemanticsMatcher("any node") { true }, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    }

    private fun assertNothingOffersJoining() {
        val texts = screenTexts()
        assertTrue("the screen has texts", texts.isNotEmpty())
        assertEquals(emptyList<String>(), texts.filter { "가입" in it })
    }

    private fun assertAbsent(vararg tags: String) = tags.forEach { compose.onNodeWithTag(it).assertDoesNotExist() }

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
        LeafdamEnvironment.serverConfig = unreachable.copy(emailSignUp = true)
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
        assertEquals(emptyList<String>(), storedSecrets())
    }

    @Test
    fun anErrorComesWithTheButtonAndStaysUntilTheValueIsRight() {
        LeafdamEnvironment.serverConfig = unreachable.copy(emailSignUp = true)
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
    fun aBuildWithoutGoogleOrEmailSignUpOffersOnlySigningIn() {
        LeafdamEnvironment.serverConfig = unreachable
        launch()
        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1")

        compose.awaitSignedOut()
        assertEquals(listOf("로그인"), compose.textsOf("account-summary"))
        assertNothingOffersJoining()
        compose.tap("open-sync")
        compose.awaitTag("account-needed")
        assertEquals(listOf("로그인"), compose.textsOf("open-account"))
        assertNothingOffersJoining()
        compose.tap("back")
        compose.openBackup()
        compose.awaitTag("account-needed")
        assertEquals(listOf("로그인"), compose.textsOf("open-account"))
        assertNothingOffersJoining()

        compose.tap("open-account")
        compose.awaitTag("sign-in")
        compose.awaitGone("account-needed")
        assertAbsent("mode-sign-up", "mode-sign-in", "sign-up", "google-sign-in", "email-sign-in-open")
        assertNothingOffersJoining()
        compose.typeAccount("plant@leafdam.test", "123456")
        compose.tap("sign-in")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.Network, "로그인"))
        assertNothingOffersJoining()

        compose.tap("sign-in-later")
        compose.awaitGone("sign-in")
        compose.openTab(Tab.PLANTS)
        compose.awaitText("plant-item-1", "몬스테라")
    }

    @Test
    fun withGoogleSetUpItIsTheMainActionAndTheEmailFormOnlySignsIn() {
        LeafdamEnvironment.serverConfig = unreachable.copy(googleWebClientId = CLIENT_ID)
        launch()
        compose.openAccount()

        fun assertStartPage() {
            compose.awaitTag("email-sign-in-open")
            compose.awaitGone("sign-in")
            compose.onNodeWithTag("google-sign-in").assertTextEquals("Google 계정으로 계속하기")
            compose.onNodeWithTag("email-sign-in-open").assertTextEquals("이메일로 로그인")
            assertAbsent("account-email-input", "mode-sign-up", "sign-up", "account-message")
            assertEquals(emptyList<String>(), screenTexts().filter { it == "가입" || "이메일로 가입" in it })
        }
        assertStartPage()
        fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        for (above in listOf("email-sign-in-open", "sign-in-later")) {
            assertTrue("the main button is in the bottom bar, under $above", bounds("google-sign-in").top >= bounds(above).bottom)
        }

        compose.tap("email-sign-in-open")
        compose.awaitTag("sign-in")
        compose.awaitGone("email-sign-in-open")
        assertAbsent("mode-sign-in", "mode-sign-up", "sign-up", "google-sign-in")
        compose.onNodeWithText("이미 만든 이메일 계정으로 로그인해요. 새 계정은 Google 계정으로 만들어요.").assertExists()
        compose.typeAccount("plant@leafdam.test", "123456")
        compose.tap("sign-in")
        compose.awaitText("account-message", authProblemMessage(AuthProblem.Network, "로그인"))

        compose.tap("back")
        assertStartPage()
        compose.tap("email-sign-in-open")
        compose.awaitTag("sign-in")
        compose.awaitGone("email-sign-in-open")
        // The form opens with the cursor in its first field, and an open keyboard takes the first back.
        compose.awaitAboveKeyboard(scenario!!, "account-email-input")
        compose.systemBack()
        compose.waitUntil("the keyboard is closed", 10_000) { !keyboardOpen() }
        compose.onNodeWithTag("sign-in").assertExists()
        compose.systemBack()
        assertStartPage()
    }

    @Test
    fun aGoogleSignInThatDoesNotGoThroughSaysWhyAndChangesNothing() {
        LeafdamEnvironment.serverConfig = unreachable.copy(googleWebClientId = CLIENT_ID)
        var asked = 0
        lateinit var answer: () -> GetCredentialResponse
        LeafdamEnvironment.googleSignIn = { activity, clientId ->
            GoogleCredentials(activity, clientId, getCredential = { _, _ ->
                asked++
                answer()
            })
        }
        launch()
        compose.addPlant("몬스테라")
        compose.awaitTag("plant-item-1")
        val plant = compose.textsOf("plant-item-1")
        compose.openAccount()

        val outcomes = listOf<Pair<AuthProblem, () -> GetCredentialResponse>>(
            AuthProblem.GoogleCanceled to { throw GetCredentialCancellationException() },
            AuthProblem.GoogleNoAccount to { throw NoCredentialException() },
            AuthProblem.GoogleFailed to { throw GetCredentialUnknownException() },
            AuthProblem.Network to { googleAnswer(fakeGoogleIdToken(CLIENT_ID, "nonce")) },
        )
        for ((problem, credential) in outcomes) {
            answer = credential
            compose.tap("google-sign-in")
            val message = authProblemMessage(problem, "Google 로그인")
            compose.awaitText("account-message", message)
            assertEquals(listOf(message), compose.textsOf("account-message"))
        }
        assertEquals(outcomes.size, asked)

        compose.tap("back")
        compose.awaitSignedOut()
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plant-item-1")
        assertEquals(plant, compose.textsOf("plant-item-1"))
        restart()
        compose.openTab(Tab.PLANTS)
        compose.awaitTag("plant-item-1")
        assertEquals(plant, compose.textsOf("plant-item-1"))
        compose.awaitSignedOut()
        assertEquals(emptyList<String>(), storedSecrets())
    }

    @Test
    fun withEmailSignUpTurnedOnTheFormBehindGoogleSignsUpToo() {
        LeafdamEnvironment.serverConfig = unreachable.copy(googleWebClientId = CLIENT_ID, emailSignUp = true)
        launch()
        compose.openAccount()
        compose.awaitTag("google-sign-in")
        compose.onNodeWithTag("email-sign-in-open").assertTextEquals("이메일로 로그인 또는 가입")

        compose.tap("email-sign-in-open")
        compose.awaitTag("mode-sign-up")
        compose.awaitGone("email-sign-in-open")
        compose.tap("mode-sign-up")
        compose.onNodeWithTag("sign-up").assertTextEquals("이메일로 가입")
    }
}
