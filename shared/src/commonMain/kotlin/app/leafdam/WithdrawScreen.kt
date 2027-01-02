package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SignInWay
import app.leafdam.auth.Withdrawal
import app.leafdam.auth.knownAccount
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.BackHandler
import app.leafdam.design.BarStatus
import app.leafdam.design.ButtonStyle
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.ui.GOOGLE_CHECKING
import app.leafdam.ui.NOT_WITHDRAWN
import app.leafdam.ui.NO_EMAIL
import app.leafdam.ui.TITLE_NOT_WITHDRAWN
import app.leafdam.ui.TITLE_WITHDRAWAL_CHECKING
import app.leafdam.ui.TITLE_WITHDRAWAL_OPEN
import app.leafdam.ui.TITLE_WITHDRAWAL_TO_CHECK
import app.leafdam.ui.WITHDRAWAL_CHECKING
import app.leafdam.ui.WITHDRAWAL_TO_CHECK
import app.leafdam.ui.WITHDRAW_AT_ONCE
import app.leafdam.ui.WITHDRAW_BY_MAIL
import app.leafdam.ui.WITHDRAW_BY_MAIL_CLOSED
import app.leafdam.ui.WITHDRAW_PAGE_FAILED
import app.leafdam.ui.WITHDRAW_QUESTION
import app.leafdam.ui.WITHDRAW_STOPPED
import app.leafdam.ui.WITHDRAW_WARNING
import app.leafdam.ui.WITHDRAW_WORDS
import app.leafdam.ui.withdrawalOpenMessage

private sealed interface WithdrawPage {
    data object Loading : WithdrawPage

    /** Asking who it is; once [sent], the deletion is on its way and nothing here can stop it. */
    data class Confirm(val account: ReauthAccount, val sent: Boolean) : WithdrawPage

    data class Unconfirmed(val account: ReauthAccount) : WithdrawPage

    data class NotWithdrawn(val account: ReauthAccount) : WithdrawPage

    data class Deleted(val account: ReauthAccount) : WithdrawPage
}

private const val CHECK = "withdraw-check"

/**
 * Asks who it is once more and deletes the account on the server at once (docs/withdrawal.md).
 * [AccountScreen] asked before that and said what goes; the page says it again in short. Until the
 * deletion is sent, back stops it and says so. From then on [Accounts.withdrawals] leads the page,
 * also after a restart: without an answer it only asks for the result and never sends a second
 * deletion, and after a refusal it starts again from the question.
 */
@Composable
internal fun WithdrawScreen(accounts: Accounts?, google: GoogleIdTokens?, navigator: ScreenNavigator, forgetDeleted: suspend (String) -> Boolean) {
    if (accounts == null) return NoAccounts("계정 탈퇴", navigator)
    val state by accounts.state.collectAsState()
    val withdrawals by accounts.withdrawals.collectAsState()
    val requests = rememberRequests()
    val snackbars = LocalSnackbars.current
    val account = state.knownAccount
    val withdrawal = account?.let { withdrawals[it.userId] }
    val current = state
    val page = when {
        current is AccountState.Deleted -> WithdrawPage.Deleted(current.account)
        account == null -> WithdrawPage.Loading
        withdrawal is Withdrawal.Unconfirmed -> WithdrawPage.Unconfirmed(account)
        withdrawal == Withdrawal.Refused -> WithdrawPage.NotWithdrawn(account)
        // Also when the old session ends meanwhile: until the deletion is sent, the user must be able to stop it.
        current is AccountState.SignedIn || withdrawal != null -> WithdrawPage.Confirm(account, withdrawal is Withdrawal.Sending)
        else -> WithdrawPage.Loading
    }
    // Nobody is signed in any more: the session ended elsewhere, or the deletion was acknowledged.
    val over = page == WithdrawPage.Loading && state != AccountState.Loading && !requests.busy
    LaunchedEffect(over) { if (over) navigator.backToRoot() }

    fun leave() {
        when (page) {
            is WithdrawPage.Confirm -> when {
                !accounts.stopWithdrawal(page.account.userId) -> return
                requests.busy -> {
                    requests.stop()
                    snackbars.show(WITHDRAW_STOPPED, aboutRecords = false)
                }
            }
            is WithdrawPage.NotWithdrawn -> accounts.dismissRefusedWithdrawal(page.account.userId)
            WithdrawPage.Loading, is WithdrawPage.Unconfirmed, is WithdrawPage.Deleted -> if (requests.busy) return
        }
        navigator.back()
    }
    BackHandler(enabled = requests.busy || withdrawal != null, onBack = ::leave)

    PageSwitch(page, kind = { it::class.simpleName.orEmpty() }) { shown ->
        when (shown) {
            WithdrawPage.Loading -> ScreenScaffold(WITHDRAW_WORDS.bar, ::leave, loading = true) {}
            is WithdrawPage.Confirm -> ConfirmPage(shown, google.takeIf { accounts.config.googleEnabled }, requests, ::leave, accounts::withdraw)
            is WithdrawPage.Unconfirmed -> UnconfirmedPage(shown.account, accounts.config.withdrawalPage, requests, ::leave) { accounts.checkWithdrawal(google) }
            is WithdrawPage.NotWithdrawn -> NotWithdrawnPage(shown.account, ::leave) { accounts.dismissRefusedWithdrawal(shown.account.userId) }
            is WithdrawPage.Deleted -> DeletedAccountPage(shown.account, requests, forgetDeleted, ::leave, navigator::backToRoot)
        }
    }
}

@Composable
private fun ConfirmPage(
    page: WithdrawPage.Confirm,
    google: GoogleIdTokens?,
    requests: Requests,
    onBack: () -> Unit,
    withdraw: suspend (password: String?, google: GoogleIdTokens?) -> AuthOutcome,
) = ProofPage(
    WITHDRAW_WORDS, "withdraw-reauth", page.account, google != null, requests,
    tagOf = { if (it == SignInWay.Google) "withdraw-google" else "withdraw-confirm" },
    prove = { password -> (withdraw(password, google) as? AuthOutcome.Failed)?.problem },
    onBack = onBack,
    dock = { way, main, submit ->
        if (way == null) {
            ActionButton("탈퇴하지 않기", "withdraw-cancel", main, ButtonStyle.Filled, onClick = onBack)
        } else {
            val byGoogle = way == SignInWay.Google
            val busy = page.sent || requests.busy
            ActionButton("탈퇴하지 않기", "withdraw-cancel", Modifier.fillMaxWidth(), enabled = !page.sent, onClick = onBack)
            if (busy) {
                val status = when {
                    page.sent -> "탈퇴 요청을 보냈어요. 지금은 중단할 수 없어요."
                    byGoogle -> "Google 계정으로 본인 확인 중이에요."
                    else -> "비밀번호로 본인 확인 중이에요."
                }
                BarStatus(status, "withdraw-status")
            }
            val text = when {
                page.sent -> "탈퇴하는 중"
                !busy -> if (byGoogle) "Google 계정 확인하고 탈퇴" else "비밀번호 확인하고 탈퇴"
                else -> if (byGoogle) GOOGLE_CHECKING else "비밀번호 확인 중"
            }
            ActionButton(text, if (byGoogle) "withdraw-google" else "withdraw-confirm", main, ButtonStyle.DestructiveFilled, busy = busy, onClick = submit)
        }
    },
    forGood = true,
    locked = page.sent,
    warning = WITHDRAW_AT_ONCE,
)

/** The way back stands above the page's main button. */
@Composable
private fun ResultPage(
    account: ReauthAccount,
    title: String,
    text: String,
    onBack: () -> Unit,
    busy: Boolean = false,
    main: @Composable (Modifier) -> Unit,
    content: @Composable () -> Unit = {},
) = ScreenScaffold(
    WITHDRAW_WORDS.bar,
    onBack,
    bottomBar = {
        MainActionBar {
            Column(it, Arrangement.spacedBy(Spacing.xs)) {
                ActionButton("돌아가기", "withdraw-back", Modifier.fillMaxWidth(), enabled = !busy, onClick = onBack)
                main(Modifier.fillMaxWidth())
            }
        }
    },
) {
    Lead(title, text, "withdraw-result", "withdraw-result-text", account.email ?: NO_EMAIL, wholeEmail = true, news = true)
    content()
}

/** The deletion was sent and nothing says whether it went through. [check] answers whether it did, and then the page is over. */
@Composable
private fun UnconfirmedPage(account: ReauthAccount, mailPage: String?, requests: Requests, onBack: () -> Unit, check: suspend () -> Boolean) {
    var checked by rememberSaveable(account.userId) { mutableStateOf(false) }
    val checking = requests.running == CHECK
    ResultPage(
        account,
        if (checking) TITLE_WITHDRAWAL_CHECKING else TITLE_WITHDRAWAL_OPEN,
        if (checking) WITHDRAWAL_CHECKING else withdrawalOpenMessage(checked, byMail = mailPage != null),
        onBack,
        busy = checking,
        main = { ActionButton(if (checking) "확인하는 중" else "탈퇴 결과 확인", CHECK, it, ButtonStyle.Filled, busy = checking) { requests.run(CHECK) { checked = !check() } } },
    ) {
        if (!checking) AppCard { WithdrawByMail(mailPage) }
    }
}

@Composable
private fun NotWithdrawnPage(account: ReauthAccount, onBack: () -> Unit, onAgain: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    ResultPage(
        account, TITLE_NOT_WITHDRAWN, NOT_WITHDRAWN, onBack,
        main = { ActionButton("탈퇴 안내 다시 보기", "withdraw-again", it, ButtonStyle.Filled) { asking = true } },
    )
    if (!asking) return
    WithdrawQuestion(
        account.email,
        onContinue = {
            asking = false
            onAgain()
        },
        onDismiss = { asking = false },
    )
}

/** What goes with the account, at once and for good. Nothing happens before [onContinue] has asked who it is. */
@Composable
internal fun WithdrawQuestion(email: String?, onContinue: () -> Unit, onDismiss: () -> Unit) = ConfirmDialog(
    title = WITHDRAW_QUESTION,
    text = WITHDRAW_WARNING,
    email = email,
    confirm = DialogAction("본인 확인하고 탈퇴", "withdraw-continue", onContinue),
    dismiss = DialogAction("탈퇴하지 않기", "withdraw-dismiss", onDismiss),
    titleTag = "withdraw-title",
    textTag = "withdraw-warning",
)

/** On the account page while a deletion has no result: the only way on is to ask for it. */
@Composable
internal fun WithdrawalToCheck(mailPage: String?, onOpen: () -> Unit) = AppCard(tag = "withdrawal-to-check") {
    AppText(TITLE_WITHDRAWAL_TO_CHECK, role = TextRole.Title)
    AppText(WITHDRAWAL_TO_CHECK, role = TextRole.Supporting)
    WithdrawByMail(mailPage)
    ActionButton("탈퇴 결과 확인", "withdraw-open-result", Modifier.fillMaxWidth(), ButtonStyle.Filled, onClick = onOpen)
}

/** Opens [page], where the user can ask by mail; without one it says that this is not possible. It settles nothing in the app. */
@Composable
private fun WithdrawByMail(page: String?) {
    if (page == null) {
        AppText(WITHDRAW_BY_MAIL_CLOSED, Modifier.tagged("withdraw-by-mail"), TextRole.Supporting)
        return
    }
    val browser = LocalUriHandler.current
    var failure by remember { mutableStateOf<Answer?>(null) }
    AppText(WITHDRAW_BY_MAIL, Modifier.tagged("withdraw-by-mail"), TextRole.Supporting)
    failure?.let { AnswerLine(it, "withdraw-page-failed") }
    ActionButton("탈퇴 요청 페이지 열기", "withdraw-page", Modifier.fillMaxWidth(), ButtonStyle.Outlined) {
        failure = try {
            browser.openUri(page)
            null
        } catch (e: IllegalArgumentException) {
            Answer(WITHDRAW_PAGE_FAILED) // no app opens web pages
        }
    }
}
