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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.AccountPartitions
import app.leafdam.data.Partition
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.BackHandler
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.EmailText
import app.leafdam.design.EmptyState
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.Hairline
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.LocalSupportingColor
import app.leafdam.design.MainActionBar
import app.leafdam.design.MenuRow
import app.leafdam.design.Notice
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SegmentedChoice
import app.leafdam.design.TextRole
import app.leafdam.design.TurningMark
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_backup
import app.leafdam.resources.leafdam_ic_cloud
import app.leafdam.resources.leafdam_ic_offline
import app.leafdam.resources.leafdam_ic_sign_out
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.ui.GOOGLE_CONTINUE
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_CONFIRMATION_SENT
import app.leafdam.ui.MESSAGE_DELETED
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.NOTE_CONTINUE_SIGNED_OUT
import app.leafdam.ui.NOTE_SIGN_OUT_ANYWAY
import app.leafdam.ui.NOTE_UNSENT_STAYS
import app.leafdam.ui.NO_EMAIL
import app.leafdam.ui.TITLE_CONFIRMATION_SENT
import app.leafdam.ui.TITLE_DELETED
import app.leafdam.ui.TITLE_REAUTH
import app.leafdam.ui.TITLE_SENT_AND_SIGNED_OUT
import app.leafdam.ui.TITLE_SIGNED_OUT
import app.leafdam.ui.WITHDRAW_QUESTION
import app.leafdam.ui.WITHDRAW_WARNING
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.conflictsLeftMessage
import app.leafdam.ui.emailProblem
import app.leafdam.ui.interruptedMessage
import app.leafdam.ui.parseCredentials
import app.leafdam.ui.passwordProblem
import app.leafdam.ui.reauthMessage
import app.leafdam.ui.signInEntry
import app.leafdam.ui.unsentLeftMessage
import app.leafdam.ui.unsentNotice
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * Keeps the active partition on the account state for as long as it is collected
 * (docs/account-partition.md): a sign-in shows that account's records and takes over records made
 * without an account, signing out shows those, and re-authentication keeps the waiting account's.
 * An account the server deleted is removed from this device with its photo files ([deletePhoto],
 * docs/withdrawal.md); a file [deletePhoto] could not delete (false) keeps the account's records
 * until a later run. When an account is signed in with a connection, its own waiting changes are
 * sent with its own session (CF-5: an account's changes left behind at sign-out go out when it
 * signs in again). A new state cancels whatever the last one still runs, so a slow send never holds
 * back a switch.
 */
suspend fun followAccounts(
    state: StateFlow<AccountState>,
    partitions: AccountPartitions,
    unsent: UnsentChanges,
    deletePhoto: suspend (String) -> Boolean,
) {
    state.collectLatest { current ->
        partitions.follow(current, deletePhoto)
        if (current is AccountState.SignedIn && !current.offline && current.userId.isNotBlank()) {
            try {
                unsent.send(current.userId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Still waiting; the change queue retries on its own.
            }
        }
    }
}

private sealed interface AccountPage {
    data object Loading : AccountPage

    data class SignedIn(val account: AccountState.SignedIn) : AccountPage

    data object Start : AccountPage

    /** The email form. [expired] is the account whose session ended; only that one may sign in then. */
    data class SignIn(val expired: ReauthAccount?) : AccountPage

    data class MailSent(val email: String) : AccountPage

    data object SignedOut : AccountPage

    data class Deleted(val account: ReauthAccount) : AccountPage
}

private enum class SignInMode { SIGN_IN, SIGN_UP }

/**
 * Google sign-in when [google] is set, email sign-in, email sign-up when the build turns it on,
 * sign-out, and signing in again after the session ended (docs/auth-client.md). Signed out with
 * Google set up, [StartPage] comes first and the email form is one step behind it; otherwise the
 * form is the page. Failures keep what was typed and say that local records are untouched; nothing
 * here writes records, only which partition is shown. Signing in closes the screen; signing out and
 * signing up leave their answer on it.
 *
 * Signing out (CF-5, docs/account-partition.md): when the account has changes the server has not
 * confirmed ([unsent]), the screen asks first, with how many. "기록을 보내고 로그아웃" signs out only
 * once nothing is left. Records that wait for the user's pick cannot be sent, so with one of those
 * the way to pick stands in its place. "그래도 로그아웃" signs out at once and leaves those changes in the account's
 * partition. Either way the guest partition is shown before the session ends, so the account's
 * records are never on screen without its session.
 *
 * "계정 탈퇴" says what goes and that it cannot be undone, then leads to [WithdrawScreen]. Once the
 * server deleted the account, here or on another device, [DeletedAccountPage] says so.
 */
@Composable
internal fun AccountScreen(
    accounts: Accounts?,
    google: GoogleIdTokens?,
    navigator: ScreenNavigator,
    partitions: AccountPartitions,
    unsent: UnsentChanges,
    overviews: SyncOverviews,
    sync: SyncStatuses,
    canBackUp: Boolean,
    forgetDeleted: suspend (String) -> Boolean,
) {
    if (accounts == null) return NoAccounts("계정", navigator)
    val state by accounts.state.collectAsState()
    val requests = rememberRequests()
    val snackbars = LocalSnackbars.current
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // never saved into instance state
    var mode by rememberSaveable { mutableStateOf(SignInMode.SIGN_IN) }
    var answer by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var mailSentTo by rememberSaveable { mutableStateOf<String?>(null) }
    var signedOut by rememberSaveable { mutableStateOf(false) }
    var sentFirst by rememberSaveable { mutableStateOf(false) }
    var emailForm by rememberSaveable { mutableStateOf(false) }
    val googleEnabled = google != null && accounts.config.googleEnabled
    val emailSignUp = accounts.config.emailSignUp
    val expired = (state as? AccountState.ReauthRequired)?.account
    LaunchedEffect(expired) {
        if (expired?.email != null) email = expired.email
    }

    fun authenticate(tag: String, action: String, call: suspend () -> AuthOutcome) = requests.run(tag) {
        answer = null
        when (val outcome = call()) {
            AuthOutcome.SignedIn -> {
                password = ""
                snackbars.show("로그인했어요.", aboutRecords = false)
                navigator.back()
            }
            is AuthOutcome.ConfirmationSent -> mailSentTo = outcome.email
            is AuthOutcome.Failed -> answer = Answer(authProblemMessage(outcome.problem, action))
            AuthOutcome.SignedOut, AuthOutcome.Deleted -> Unit
        }
    }

    /** Hides the account's records first, then ends the session. Closing the screen must not stop it in between. */
    suspend fun signOut(sent: Boolean) = withContext(NonCancellable) {
        sentFirst = sent
        partitions.show(Partition.Guest)
        password = ""
        mode = SignInMode.SIGN_IN
        signedOut = true
        emailForm = false
        accounts.signOut(google)
    }

    /** Hides the expired account's records without signing in; they stay on this device. */
    suspend fun goOnSignedOut() {
        partitions.show(Partition.Guest)
        accounts.forgetExpiredAccount()
        snackbars.show("로그인 없이 계속 써요.", aboutRecords = false)
        navigator.back()
    }

    val leave = leaveGuard(changed = false, requests.busy, navigator::back)
    fun signInWithGoogle() {
        if (google != null) authenticate("google-sign-in", "Google 로그인") { accounts.signInWithGoogle(google) }
    }

    fun closeEmailForm() {
        if (requests.busy) return
        emailForm = false
        answer = null
    }
    val page = when (val current = state) {
        AccountState.Loading -> AccountPage.Loading
        is AccountState.SignedIn -> AccountPage.SignedIn(current)
        is AccountState.ReauthRequired -> AccountPage.SignIn(current.account)
        is AccountState.Deleted -> AccountPage.Deleted(current.account)
        AccountState.SignedOut -> when {
            signedOut -> AccountPage.SignedOut
            else -> mailSentTo?.let { AccountPage.MailSent(it) }
                ?: if (googleEnabled && !emailForm) AccountPage.Start else AccountPage.SignIn(expired = null)
        }
    }
    LaunchedEffect(page is AccountPage.SignedIn) { if (page is AccountPage.SignedIn) requests.forgetInterrupted() }
    PageSwitch(page, kind = { it::class.simpleName.orEmpty() }) { shown ->
        when (shown) {
            AccountPage.Loading -> ScreenScaffold("계정", leave, loading = true) {}
            is AccountPage.SignedIn -> SignedInPage(shown.account, page is AccountPage.SignedIn, requests, unsent, overviews, sync, canBackUp, navigator, leave, ::signOut)
            AccountPage.Start -> StartPage(
                emailSignUp, answer, requests,
                onGoogle = ::signInWithGoogle,
                onEmail = {
                    emailForm = true
                    answer = null
                },
                onLater = leave,
                onBack = leave,
            )
            is AccountPage.SignIn -> {
                val fromStart = googleEnabled && shown.expired == null
                SignInPage(
                    shown.expired, mode, email, password, answer, requests,
                    googleEnabled = googleEnabled,
                    emailSignUp = emailSignUp,
                    fromStart = fromStart,
                    onMode = {
                        mode = it
                        answer = null
                    },
                    onEmail = { email = it },
                    onPassword = { password = it },
                    onSignIn = { address -> authenticate("sign-in", "로그인") { accounts.signIn(address, password) } },
                    onSignUp = { address -> authenticate("sign-up", "가입") { accounts.signUp(address, password) } },
                    onGoogle = ::signInWithGoogle,
                    onLater = { if (shown.expired == null) leave() else requests.run("forget-account") { goOnSignedOut() } },
                    onBack = if (fromStart) ::closeEmailForm else leave,
                )
            }
            is AccountPage.MailSent -> AnswerPage(TITLE_CONFIRMATION_SENT, MESSAGE_CONFIRMATION_SENT, leave, "로그인하기", shown.email) {
                mailSentTo = null
                mode = SignInMode.SIGN_IN
            }
            AccountPage.SignedOut ->
                AnswerPage(if (sentFirst) TITLE_SENT_AND_SIGNED_OUT else TITLE_SIGNED_OUT, MESSAGE_SIGNED_OUT, leave, "다시 로그인") { signedOut = false }
            is AccountPage.Deleted -> DeletedAccountPage(shown.account, requests, forgetDeleted, leave, navigator::backToRoot)
        }
    }
}

@Composable
internal fun NoAccounts(bar: String, navigator: ScreenNavigator) = ScreenScaffold(bar, navigator::back) {
    EmptyState("이 앱에서는 로그인할 수 없어요", "이 기기의 기록은 계속 볼 수 있어요.", "account-unavailable", Res.drawable.leafdam_scene_problem) {
        ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back)
    }
}

/** What signing up or signing out led to, and the way to the sign-in form. */
@Composable
private fun AnswerPage(title: String, text: String, onBack: () -> Unit, next: String, email: String? = null, onNext: () -> Unit) = ScreenScaffold("계정", onBack) {
    EmptyState(title, text, "account-answer", Res.drawable.leafdam_scene_all_done, supportingTag = "account-message", news = true, email = email) {
        ActionButton(next, "go-sign-in", it, ButtonStyle.Filled, onClick = onNext)
    }
}

/**
 * The server deleted [account] (TW-2). "확인" has [forgetDeleted] remove what is left of it on this
 * device; while a photo file is left that answers false, and the page stays and says so.
 */
@Composable
internal fun DeletedAccountPage(
    account: ReauthAccount,
    requests: Requests,
    forgetDeleted: suspend (String) -> Boolean,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    var filesLeft by remember(account.userId) { mutableStateOf(false) }
    ScreenScaffold("계정", onBack) {
        EmptyState(
            TITLE_DELETED,
            if (filesLeft) MESSAGE_DELETED_FILES_LEFT else MESSAGE_DELETED,
            "account-deleted-title",
            if (filesLeft) Res.drawable.leafdam_scene_problem else Res.drawable.leafdam_scene_all_done,
            supportingTag = if (filesLeft) "deleted-files-left" else "account-deleted",
            news = true,
            email = account.email,
        ) {
            RequestButton("확인", "정리하는 중", "deleted-ack", requests, ButtonStyle.Filled) {
                requests.run("deleted-ack") {
                    filesLeft = !forgetDeleted(account.userId)
                    if (!filesLeft) onDone()
                }
            }
        }
    }
}

/** Signed out where Google is set up: joining or signing in with Google, or the email form one step away. */
@Composable
private fun StartPage(
    emailSignUp: Boolean,
    answer: Answer?,
    requests: Requests,
    onGoogle: () -> Unit,
    onEmail: () -> Unit,
    onLater: () -> Unit,
    onBack: () -> Unit,
) = ScreenScaffold(
    signInEntry(canJoin = true),
    onBack,
    bottomBar = { MainActionBar { RequestButton(GOOGLE_CONTINUE, "Google 계정 확인 중", "google-sign-in", requests, ButtonStyle.Filled, onGoogle) } },
) {
    Lead("반가워요", "Google 계정으로 가입하거나 로그인해요. 식물 기록을 다른 기기에서도 이어서 보세요.")
    answer?.let { AnswerNotice(it, "account-message") }
    val byEmail = "이메일로 ${signInEntry(emailSignUp)}"
    RequestButton(byEmail, byEmail, "email-sign-in-open", requests, ButtonStyle.Outlined, onEmail)
    RequestButton("나중에 로그인", "나중에 로그인", "sign-in-later", requests, ButtonStyle.Text, onLater)
}

/** The email form. [fromStart]: it was opened from [StartPage], where back leads and where the Google button is. */
@Composable
private fun SignInPage(
    expired: ReauthAccount?,
    mode: SignInMode,
    email: String,
    password: String,
    answer: Answer?,
    requests: Requests,
    googleEnabled: Boolean,
    emailSignUp: Boolean,
    fromStart: Boolean,
    onMode: (SignInMode) -> Unit,
    onEmail: (String) -> Unit,
    onPassword: (String) -> Unit,
    onSignIn: (email: String) -> Unit,
    onSignUp: (email: String) -> Unit,
    onGoogle: () -> Unit,
    onLater: () -> Unit,
    onBack: () -> Unit,
) {
    val signingUp = emailSignUp && expired == null && mode == SignInMode.SIGN_UP
    BackHandler(enabled = fromStart, onBack = onBack)
    var emailError by rememberSaveable { mutableStateOf<String?>(null) }
    var passwordError by rememberSaveable { mutableStateOf<String?>(null) }
    val emailFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    FocusOnOpen(if (expired == null) emailFocus else passwordFocus)
    LaunchedEffect(requests.interrupted) {
        val action = when (requests.interrupted) {
            "sign-in" -> "로그인"
            "sign-up" -> "가입"
            else -> return@LaunchedEffect
        }
        passwordError = interruptedMessage(action)
        requests.forgetInterrupted()
        passwordFocus.requestFocus()
    }

    fun submit() {
        val input = parseCredentials(email, password)
        emailError = input.emailError
        passwordError = input.passwordError
        when {
            input.email == null -> emailFocus.requestFocus()
            !input.valid -> passwordFocus.requestFocus()
            signingUp -> onSignUp(input.email)
            else -> onSignIn(input.email)
        }
    }

    ScreenScaffold(
        when {
            expired != null -> "다시 로그인"
            fromStart -> "이메일로 ${signInEntry(emailSignUp)}"
            else -> signInEntry(emailSignUp)
        },
        onBack,
        bottomBar = {
            MainActionBar {
                if (signingUp) {
                    RequestButton("이메일로 가입", "가입하는 중", "sign-up", requests, ButtonStyle.Filled) { submit() }
                } else {
                    RequestButton("로그인", "로그인하는 중", "sign-in", requests, ButtonStyle.Filled) { submit() }
                }
            }
        },
    ) {
        when {
            expired != null -> Lead(TITLE_REAUTH, reauthMessage(expired), supportingTag = "reauth-message", email = expired.email)
            signingUp -> Lead("계정을 만들어요", "식물 기록을 다른 기기에서도 이어서 보세요.")
            fromStart && !emailSignUp -> Lead("이메일로 로그인", "이미 만든 이메일 계정으로 로그인해요. 새 계정은 Google 계정으로 만들어요.")
            else -> Lead("반가워요", "식물 기록을 다른 기기에서도 이어서 보세요.")
        }
        if (expired == null && emailSignUp) {
            val modes = listOf(Choice(SignInMode.SIGN_IN, "로그인", "mode-sign-in"), Choice(SignInMode.SIGN_UP, "가입", "mode-sign-up"))
            SegmentedChoice(modes, mode, enabled = !requests.busy, onMode)
        }
        AppCard {
            LabeledField(
                "이메일", email, "account-email-input", emailError, placeholder = "name@example.com",
                keyboardType = KeyboardType.Email, imeAction = ImeAction.Next, onImeAction = { passwordFocus.requestFocus() },
                autofill = ContentType.EmailAddress, enabled = !requests.busy, focus = emailFocus,
            ) { typed ->
                emailError = emailError?.let { emailProblem(typed) }
                onEmail(typed)
            }
            LabeledField(
                "비밀번호", password, "account-password", passwordError, helper = if (signingUp) "6자 이상 입력해 주세요." else null,
                onImeAction = { submit() }, password = true, autofill = if (signingUp) ContentType.NewPassword else ContentType.Password,
                enabled = !requests.busy, focus = passwordFocus,
            ) { typed ->
                passwordError = passwordError.takeIf { passwordProblem(typed) != null }
                onPassword(typed)
            }
            if (googleEnabled && expired != null) RequestButton("Google로 로그인", "Google 계정 확인 중", "google-sign-in", requests, ButtonStyle.Outlined, onGoogle)
        }
        answer?.let { AnswerNotice(it, "account-message") }
        if (expired == null) {
            RequestButton("나중에 로그인", "나중에 로그인", "sign-in-later", requests, ButtonStyle.Text, onLater)
        } else {
            AppCard {
                AppText("로그인하지 않아도 괜찮아요", role = TextRole.Title)
                AppText(NOTE_CONTINUE_SIGNED_OUT, role = TextRole.Supporting)
                RequestButton("로그인 없이 계속 쓰기", "바꾸는 중", "forget-account", requests, ButtonStyle.Outlined, onLater)
            }
        }
    }
}

@Composable
private fun SignedInPage(
    account: AccountState.SignedIn,
    stillSignedIn: Boolean,
    requests: Requests,
    unsent: UnsentChanges,
    overviews: SyncOverviews,
    sync: SyncStatuses,
    canBackUp: Boolean,
    navigator: ScreenNavigator,
    onBack: () -> Unit,
    signOut: suspend (sent: Boolean) -> Unit,
) {
    val overview = syncOverview(overviews, account.userId, sync)
    // Unsent changes of the account while the question before signing out is open; null when closed.
    var unsentWaiting by rememberSaveable(account.userId) { mutableStateOf<Int?>(null) }
    var notAllSent by rememberSaveable(account.userId) { mutableStateOf(false) }
    var askingWithdrawal by rememberSaveable(account.userId) { mutableStateOf(false) }
    ScreenScaffold("계정", onBack) {
        Lead("내 계정", "다른 기기와 식물 기록을 이어서 볼 수 있어요.")
        if (account.offline) Notice(MESSAGE_ACCOUNT_OFFLINE, Res.drawable.leafdam_ic_offline, textTag = "account-offline")
        AppCard {
            EmailText(account.email ?: NO_EMAIL, Modifier.tagged("account-email"), TextRole.Section)
            if (!account.offline) Badge("로그인되어 있어요")
        }
        RowsCard {
            MenuRow(Res.drawable.leafdam_ic_cloud, "동기화", "account-sync", syncLine(overview)) {
                navigator.open(Screen.Sync)
            }
            if (canBackUp) {
                Hairline()
                MenuRow(Res.drawable.leafdam_ic_backup, "백업 및 복원", "account-backup", "이 계정의 기록을 파일로 보관해요") { navigator.open(Screen.Backup) }
            }
            Hairline()
            MenuRow(
                Res.drawable.leafdam_ic_sign_out,
                "로그아웃",
                "sign-out",
                "기록은 이 기기에 남아요",
                enabled = !requests.busy,
                // No arrow: it signs out at once and leads nowhere.
                trailing = { if (requests.running == "sign-out") TurningMark(LocalSupportingColor.current) },
            ) {
                requests.run("sign-out") {
                    notAllSent = false
                    val count = unsentCount(unsent, account.userId)
                    if (count == 0) signOut(false) else unsentWaiting = count
                }
            }
        }
        AppCard {
            AppText("계정 관리", role = TextRole.Title)
            AppText("탈퇴하면 계정과 기록을 되살릴 수 없어요.", role = TextRole.Supporting)
            ActionButton("계정 탈퇴", "withdraw-open", style = ButtonStyle.Destructive, enabled = !requests.busy) { askingWithdrawal = true }
        }
    }
    if (!stillSignedIn) return // the page is on its way out, and a dialog would outlast it
    unsentWaiting?.let { waiting ->
        val sending = requests.running == "sync-then-sign-out"
        val leaving = requests.running == "sign-out-anyway"
        val toPick = overview?.checks?.firstOrNull { it.conflicts > 0 }.takeIf { !sending }
        ConfirmDialog(
            title = unsentNotice(waiting),
            text = if (toPick != null) NOTE_UNSENT_STAYS else NOTE_SIGN_OUT_ANYWAY,
            confirm = if (toPick != null) {
                DialogAction("확인할 기록 보기", "sign-out-conflicts") {
                    unsentWaiting = null
                    navigator.open(toPick.opens)
                }
            } else {
                DialogAction(if (sending) "보내는 중" else "기록을 보내고 로그아웃", "sync-then-sign-out") {
                    requests.run("sync-then-sign-out") {
                        notAllSent = false
                        val left = sendForSignOut(unsent, account.userId, waiting)
                        notAllSent = left > 0
                        if (left == 0) signOut(true) else unsentWaiting = left
                    }
                }
            },
            other = DialogAction(if (leaving) "로그아웃하는 중" else "그래도 로그아웃", "sign-out-anyway") { requests.run("sign-out-anyway") { signOut(false) } },
            dismiss = DialogAction("로그아웃하지 않기", "sign-out-cancel") { unsentWaiting = null },
            titleTag = "unsent-notice",
            textTag = "sign-out-anyway-note",
            destructive = false,
            busy = sending,
            otherBusy = leaving,
            problem = when {
                toPick != null -> conflictsLeftMessage(overview?.conflicts ?: 1)
                notAllSent -> unsentLeftMessage(waiting)
                else -> null
            },
            problemTag = "account-message",
        )
    }
    if (askingWithdrawal) {
        ConfirmDialog(
            title = WITHDRAW_QUESTION,
            text = WITHDRAW_WARNING,
            email = account.email,
            confirm = DialogAction("본인 확인하고 탈퇴", "withdraw-continue") {
                askingWithdrawal = false
                navigator.open(Screen.Withdraw)
            },
            dismiss = DialogAction("탈퇴하지 않기", "withdraw-dismiss") { askingWithdrawal = false },
            titleTag = "withdraw-title",
            textTag = "withdraw-warning",
        )
    }
}

/** A count that cannot be read is not zero: the question is asked with an unknown count of at least one. */
private suspend fun unsentCount(unsent: UnsentChanges, userId: String): Int = try {
    unsent.count(userId)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    1
}

/** A failed send leaves everything waiting. */
private suspend fun sendForSignOut(unsent: UnsentChanges, userId: String, waiting: Int): Int = try {
    unsent.send(userId)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    waiting
}
