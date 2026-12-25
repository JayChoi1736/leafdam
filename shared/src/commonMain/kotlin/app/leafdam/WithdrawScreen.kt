package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.design.AppCard
import app.leafdam.design.ButtonStyle
import app.leafdam.design.EmailText
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.MainActionBar
import app.leafdam.design.Notice
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.ui.NO_EMAIL
import app.leafdam.ui.WITHDRAW_REAUTH
import app.leafdam.ui.WITHDRAW_REAUTH_GOOGLE
import app.leafdam.ui.interruptedMessage
import app.leafdam.ui.passwordProblem
import app.leafdam.ui.withdrawProblemMessage

/**
 * Asks who it is once more, with the password or the Google account, and deletes the account on the
 * server at once (docs/withdrawal.md). Offline, with a wrong password or another account nothing
 * changes. [AccountScreen] asked before that and said what goes; the page says it again in short.
 */
@Composable
internal fun WithdrawScreen(accounts: Accounts?, google: GoogleIdTokens?, navigator: ScreenNavigator, forgetDeleted: suspend (String) -> Boolean) {
    if (accounts == null) return NoAccounts("계정 탈퇴", navigator)
    val state by accounts.state.collectAsState()
    val requests = rememberRequests()
    val leave = leaveGuard(changed = false, requests.busy, navigator::back)
    // Nobody is signed in any more: the session ended elsewhere, or the deletion was acknowledged. A
    // withdrawal under way goes on to its answer first; closing the page would drop it.
    val over = (state == AccountState.SignedOut || state is AccountState.ReauthRequired) && !requests.busy
    LaunchedEffect(over) { if (over) navigator.backToRoot() }
    PageSwitch(state, kind = { it::class.simpleName.orEmpty() }) { shown ->
        when (shown) {
            is AccountState.SignedIn -> ConfirmPage(shown, google.takeIf { accounts.config.googleEnabled }, requests, leave, accounts::withdraw)
            is AccountState.Deleted -> DeletedAccountPage(shown.account, requests, forgetDeleted, leave, navigator::backToRoot)
            AccountState.Loading, AccountState.SignedOut, is AccountState.ReauthRequired -> ScreenScaffold("계정 탈퇴", leave, loading = true) {}
        }
    }
}

@Composable
private fun ConfirmPage(
    account: AccountState.SignedIn,
    google: GoogleIdTokens?,
    requests: Requests,
    onBack: () -> Unit,
    withdraw: suspend (password: String?, google: GoogleIdTokens?) -> AuthOutcome,
) {
    var password by remember { mutableStateOf("") } // never saved into instance state
    var passwordError by rememberSaveable { mutableStateOf<String?>(null) }
    var answer by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var refused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    FocusOnOpen(focus)
    LaunchedEffect(requests.interrupted) {
        if (requests.interrupted != "withdraw-confirm") return@LaunchedEffect
        passwordError = interruptedMessage("본인 확인")
        requests.forgetInterrupted()
        focus.requestFocus()
    }
    // A field takes the cursor only once the request is over and it can be used again.
    LaunchedEffect(refused, requests.busy) {
        if (!refused || requests.busy) return@LaunchedEffect
        refused = false
        focus.requestFocus()
    }

    /** A wrong password is said at its field, everything else on the page. */
    fun request(tag: String, password: String?, google: GoogleIdTokens?, onAnswer: () -> Unit = {}) = requests.run(tag) {
        answer = null
        val outcome = withdraw(password, google)
        onAnswer()
        val problem = (outcome as? AuthOutcome.Failed)?.problem ?: return@run
        refused = password != null && problem == AuthProblem.WrongCredentials
        if (refused) passwordError = withdrawProblemMessage(problem) else answer = Answer(withdrawProblemMessage(problem))
    }

    fun submit() {
        passwordError = passwordProblem(password)
        if (passwordError != null) focus.requestFocus() else request("withdraw-confirm", password, null) { password = "" }
    }

    ScreenScaffold(
        "계정 탈퇴",
        onBack,
        bottomBar = {
            MainActionBar { RequestButton("비밀번호 확인하고 탈퇴", "탈퇴하는 중", "withdraw-confirm", requests, ButtonStyle.Destructive) { submit() } }
        },
    ) {
        Lead("본인인지 확인할게요", if (google != null) WITHDRAW_REAUTH_GOOGLE else WITHDRAW_REAUTH, supportingTag = "withdraw-reauth")
        AppCard {
            EmailText(account.email ?: NO_EMAIL, Modifier.tagged("account-email"), TextRole.Title)
            LabeledField(
                "비밀번호", password, "withdraw-password", passwordError, onImeAction = { submit() }, password = true,
                autofill = ContentType.Password, enabled = !requests.busy, focus = focus,
            ) { typed ->
                passwordError = passwordError.takeIf { passwordProblem(typed) != null }
                password = typed
            }
            if (google != null) {
                RequestButton("Google 계정 확인하고 탈퇴", "Google 계정 확인 중", "withdraw-google", requests, ButtonStyle.Outlined) {
                    request("withdraw-google", null, google)
                }
            }
        }
        answer?.let { AnswerNotice(it, "account-message") }
        Notice("확인하면 이 계정의 기록과 사진이 바로 지워지고 되돌릴 수 없어요.", Res.drawable.leafdam_ic_info, quiet = true)
        RequestButton("탈퇴하지 않기", "탈퇴하지 않기", "withdraw-cancel", requests, ButtonStyle.Text, onBack)
    }
}
