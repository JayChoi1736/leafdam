package app.leafdam

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.confirmationSentMessage
import app.leafdam.ui.parseCredentials
import app.leafdam.ui.reauthMessage
import kotlinx.coroutines.launch

/** The account line on the home screen: sign-in entry, the signed-in address, or the re-auth notice. */
@Composable
internal fun AccountSummary(accounts: Accounts, navigator: Navigator) {
    val state by accounts.state.collectAsState()
    when (val current = state) {
        AccountState.Loading -> Unit
        AccountState.SignedOut -> ActionButton("로그인 · 가입", "open-account") { navigator.open(Screen.Account) }
        is AccountState.SignedIn -> {
            BasicText("로그인: ${current.email ?: "이메일 없는 계정"}", Modifier.testTag("account-summary"), style = SecondaryStyle)
            if (current.offline) BasicText(MESSAGE_ACCOUNT_OFFLINE, Modifier.testTag("account-offline"), style = SecondaryStyle)
            ActionButton("계정", "open-account") { navigator.open(Screen.Account) }
        }
        is AccountState.ReauthRequired -> {
            BasicText(reauthMessage(current.account), Modifier.testTag("reauth-notice"), style = ErrorStyle)
            ActionButton("다시 로그인", "open-account") { navigator.open(Screen.Account) }
        }
    }
}

/**
 * Email sign-up and sign-in, Google sign-in when [google] is set, sign-out, and signing in again
 * after the session ended (docs/auth-client.md). Failures keep what was typed and say that local
 * records are untouched; nothing here writes local records.
 */
@Composable
internal fun AccountScreen(accounts: Accounts?, google: GoogleIdTokens?, navigator: Navigator) {
    if (accounts == null) {
        ScreenColumn {
            Title("계정")
            BasicText("서버 설정이 없어 계정 기능을 쓸 수 없어요. 기록은 이 기기에서 그대로 쓸 수 있어요.", style = BodyStyle)
            ActionButton("목록으로", "back") { navigator.back() }
        }
        return
    }
    val state by accounts.state.collectAsState()
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // never saved into instance state
    var emailError by rememberSaveable { mutableStateOf<String?>(null) }
    var passwordError by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val reauth = (state as? AccountState.ReauthRequired)?.account
    LaunchedEffect(reauth) {
        if (reauth?.email != null) email = reauth.email
    }

    fun run(action: String, block: suspend () -> AuthOutcome) {
        if (busy) return // a second tap before the first request ends is dropped
        busy = true
        message = null
        scope.launch {
            val outcome = block()
            message = when (outcome) {
                AuthOutcome.SignedIn -> null
                is AuthOutcome.ConfirmationSent -> confirmationSentMessage(outcome.email)
                AuthOutcome.SignedOut -> MESSAGE_SIGNED_OUT
                is AuthOutcome.Failed -> authProblemMessage(outcome.problem, action, reauth)
            }
            busy = false
            if (outcome == AuthOutcome.SignedIn) {
                password = ""
                if (navigator.current == Screen.Account) navigator.back()
            }
        }
    }

    fun submit(action: String, call: suspend (String, String) -> AuthOutcome) {
        val input = parseCredentials(email, password)
        emailError = input.emailError
        passwordError = input.passwordError
        val checked = input.email ?: return
        if (!input.valid) return
        run(action) { call(checked, password) }
    }

    ScreenColumn {
        when (val current = state) {
            AccountState.Loading -> Title("계정")
            is AccountState.SignedIn -> {
                Title("계정")
                BasicText("로그인한 계정: ${current.email ?: "이메일 없는 계정"}", Modifier.testTag("account-email"), style = BodyStyle)
                if (current.offline) BasicText(MESSAGE_ACCOUNT_OFFLINE, Modifier.testTag("account-offline"), style = SecondaryStyle)
                message?.let { BasicText(it, Modifier.testTag("account-message"), style = BodyStyle) }
                ActionButton("로그아웃", "sign-out", enabled = !busy) {
                    run("로그아웃") {
                        password = ""
                        accounts.signOut(google)
                    }
                }
            }
            AccountState.SignedOut, is AccountState.ReauthRequired -> {
                Title(if (reauth != null) "다시 로그인" else "로그인 · 가입")
                reauth?.let { BasicText(reauthMessage(it), Modifier.testTag("reauth-message"), style = ErrorStyle) }
                LabeledField("이메일", email, "account-email-input", emailError, KeyboardType.Email) {
                    email = it
                    emailError = null
                }
                LabeledField("비밀번호 (6자 이상)", password, "account-password", passwordError, password = true) {
                    password = it
                    passwordError = null
                }
                message?.let { BasicText(it, Modifier.testTag("account-message"), style = BodyStyle) }
                ActionButton("로그인", "sign-in", enabled = !busy, primary = true) {
                    submit("로그인") { address, secret -> accounts.signIn(address, secret) }
                }
                if (reauth == null) {
                    ActionButton("이메일로 가입", "sign-up", enabled = !busy) {
                        submit("가입") { address, secret -> accounts.signUp(address, secret) }
                    }
                }
                if (google != null && accounts.config.googleEnabled) {
                    ActionButton("Google로 로그인", "google-sign-in", enabled = !busy) {
                        run("Google 로그인") { accounts.signInWithGoogle(google) }
                    }
                }
                if (reauth != null) {
                    // Dismisses the notice without signing in; the records stay on this device.
                    ActionButton("로그인하지 않고 계속 쓰기", "forget-account", enabled = !busy) {
                        scope.launch { accounts.forgetExpiredAccount() }
                    }
                }
            }
        }
        ActionButton("목록으로", "back") { navigator.back() }
    }
}
