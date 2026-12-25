package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.data.AccountExports
import app.leafdam.data.AccountPartitions
import app.leafdam.data.Partition
import app.leafdam.data.UnsentChanges
import app.leafdam.design.announced
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.Notice
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.ui.ERROR_PASSWORD
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.MIN_PASSWORD_LENGTH
import app.leafdam.ui.NOTE_CONTINUE_SIGNED_OUT
import app.leafdam.ui.NOTE_EXPORT
import app.leafdam.ui.NOTE_RESTORE
import app.leafdam.ui.NOTE_SIGN_OUT_ANYWAY
import app.leafdam.ui.TITLE_DELETED
import app.leafdam.ui.TITLE_REAUTH
import app.leafdam.ui.WITHDRAW_REAUTH
import app.leafdam.ui.WITHDRAW_REAUTH_GOOGLE
import app.leafdam.ui.WITHDRAW_WARNING
import app.leafdam.ui.authProblemMessage
import app.leafdam.ui.confirmationSentMessage
import app.leafdam.ui.deletedMessage
import app.leafdam.ui.exportMessage
import app.leafdam.ui.parseCredentials
import app.leafdam.ui.reauthMessage
import app.leafdam.ui.restoreMessage
import app.leafdam.ui.unsentLeftMessage
import app.leafdam.ui.unsentNotice
import app.leafdam.ui.withdrawProblemMessage
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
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

/**
 * Email sign-up and sign-in, Google sign-in when [google] is set, sign-out, and signing in again
 * after the session ended (docs/auth-client.md). Failures keep what was typed and say that local
 * records are untouched; nothing here writes records, only which partition is shown.
 *
 * Signing out (CF-5, docs/account-partition.md): when the account has changes the server has not
 * confirmed ([unsent]), the screen says how many and offers "동기화 후 로그아웃" first; it signs
 * out only once nothing is left. "그래도 로그아웃" signs out at once and leaves those changes in the
 * account's partition. Either way the guest partition is shown before the session ends, so the
 * account's records are never on screen without its session.
 *
 * Deleting the account (docs/withdrawal.md): "계정 탈퇴" says what goes and that it cannot be undone,
 * then asks for the password again (or the Google account) and deletes the account on the server at
 * once. Offline or with a wrong password nothing changes. Once the server deleted it, here or on
 * another device, the screen says so and [forgetDeleted] removes what is left on this device; while
 * a photo file is left it answers false and the screen stays, saying so.
 *
 * Exporting (docs/export-format.md): with [exports] set, a signed-in account gets "기록 내보내기",
 * which opens the system "save as" picker with [exportName] and writes only that account's records
 * and photos to the picked file. Canceling the picker writes nothing; nothing is sent anywhere.
 *
 * Restoring (docs/export-format.md): with [exports] set, a signed-in account also gets "기록 복원",
 * which opens the system "open" picker and restores the picked export into that account. The file is
 * checked whole before anything is written, rows already here stay as they are, and the restored
 * rows wait in the change queue like any other change. Canceling the picker restores nothing; the
 * picked file is only read.
 */
@Composable
internal fun AccountScreen(
    accounts: Accounts?,
    google: GoogleIdTokens?,
    navigator: ScreenNavigator,
    partitions: AccountPartitions,
    unsent: UnsentChanges,
    forgetDeleted: suspend (String) -> Boolean = { true },
    exports: AccountExports? = null,
    exportName: String = "",
) {
    if (accounts == null) {
        ScreenScaffold("계정", onBack = navigator::back) {
            AppCard { AppText("서버 설정이 없어 계정 기능을 쓸 수 없어요. 이 기기의 기록은 계속 쓸 수 있어요.") }
        }
        return
    }
    val state by accounts.state.collectAsState()
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // never saved into instance state
    var emailError by rememberSaveable { mutableStateOf<String?>(null) }
    var passwordError by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var runningTag by remember { mutableStateOf<String?>(null) }
    val busy = runningTag != null
    val emailFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val snackbars = LocalSnackbars.current
    val scope = rememberCoroutineScope()
    val reauth = (state as? AccountState.ReauthRequired)?.account
    val signedIn = state as? AccountState.SignedIn
    // Unsent changes of the signed-in account while the sign-out question is open; null when closed.
    var unsentWaiting by rememberSaveable(signedIn?.userId) { mutableStateOf<Int?>(null) }
    // The account deletion section is open.
    var withdrawing by rememberSaveable(signedIn?.userId) { mutableStateOf(false) }
    var focusedOnOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (focusedOnOpen || state == AccountState.Loading) return@LaunchedEffect
        focusedOnOpen = true
        when (state) {
            AccountState.SignedOut -> emailFocus.requestFocus()
            is AccountState.ReauthRequired -> passwordFocus.requestFocus()
            else -> Unit
        }
    }
    LaunchedEffect(reauth) {
        if (reauth?.email != null) email = reauth.email
    }

    /** Runs [block] for the button [tag], once at a time, and shows the message it returns. */
    fun act(tag: String, block: suspend () -> String?) {
        if (runningTag != null) return
        runningTag = tag
        message = null
        scope.launch {
            message = block()?.let(::Answer)
            runningTag = null
        }
    }

    fun run(tag: String, action: String, block: suspend () -> AuthOutcome) = act(tag) {
        val outcome = block()
        if (outcome == AuthOutcome.SignedIn) {
            password = ""
            snackbars.show("로그인했어요.", aboutRecords = false)
            navigator.back()
        }
        when (outcome) {
            AuthOutcome.SignedIn -> null
            is AuthOutcome.ConfirmationSent -> confirmationSentMessage(outcome.email)
            AuthOutcome.SignedOut -> MESSAGE_SIGNED_OUT
            AuthOutcome.Deleted -> null
            is AuthOutcome.Failed -> authProblemMessage(outcome.problem, action, reauth)
        }
    }

    fun submit(tag: String, action: String, call: suspend (String, String) -> AuthOutcome) {
        val input = parseCredentials(email, password)
        emailError = input.emailError
        passwordError = input.passwordError
        when {
            input.email == null -> emailFocus.requestFocus()
            !input.valid -> passwordFocus.requestFocus()
            else -> run(tag, action) { call(input.email, password) }
        }
    }

    // The account is read when the picker answers: whoever is signed in then is the one exported.
    val save = exports?.rememberSaver { uri ->
        val target = uri ?: return@rememberSaver
        val account = accounts.state.value as? AccountState.SignedIn ?: return@rememberSaver
        act("export") { exportMessage(exports.write(account.userId, target)) }
    }

    // As with the export, the account is read when the picker answers.
    val open = exports?.rememberOpener { uri ->
        val source = uri ?: return@rememberOpener
        val account = accounts.state.value as? AccountState.SignedIn ?: return@rememberOpener
        act("restore") { restoreMessage(exports.restore(account.userId, source)) }
    }

    /** Hides the account's records first, then ends the session. Closing the screen must not stop it in between. */
    suspend fun signOut(): String = withContext(NonCancellable) {
        partitions.show(Partition.Guest)
        password = ""
        unsentWaiting = null
        accounts.signOut(google)
        MESSAGE_SIGNED_OUT
    }

    fun signIn() = submit("sign-in", "로그인") { address, secret -> accounts.signIn(address, secret) }

    fun withdraw() {
        if (password.length < MIN_PASSWORD_LENGTH) {
            passwordError = ERROR_PASSWORD
            passwordFocus.requestFocus()
        } else {
            act("withdraw-confirm") { withdrawMessage(accounts.withdraw(password, null), signedIn?.email).also { password = "" } }
        }
    }

    val title = when (state) {
        AccountState.Loading, is AccountState.SignedIn -> "계정"
        is AccountState.Deleted -> "계정 삭제됨"
        AccountState.SignedOut -> "로그인 · 가입"
        is AccountState.ReauthRequired -> "다시 로그인"
    }
    // An export writes on after the screen is closed; every other request would stop halfway.
    val leave = leaveGuard(changed = false, busy = busy && runningTag != "export", navigator::back)
    // The button the password leads to; in the bar it stays above the keyboard.
    val mainButton: (@Composable () -> Unit)? = when {
        state == AccountState.SignedOut || reauth != null -> {
            { AccountButton("로그인", "sign-in", runningTag, ButtonStyle.Filled) { signIn() } }
        }
        signedIn != null && withdrawing -> {
            { AccountButton("비밀번호 확인 후 탈퇴", "withdraw-confirm", runningTag, ButtonStyle.Destructive) { withdraw() } }
        }
        else -> null
    }
    ScreenScaffold(
        title,
        onBack = leave,
        loading = state == AccountState.Loading,
        bottomBar = mainButton?.let { button -> { MainActionBar { button() } } },
    ) {
        when (val current = state) {
            AccountState.Loading -> Unit
            is AccountState.SignedIn -> {
                Lead(current.email ?: "이메일 없는 계정", if (current.offline) null else "로그인되어 있어요", titleTag = "account-email")
                if (current.offline) Notice(MESSAGE_ACCOUNT_OFFLINE, Res.drawable.leafdam_ic_info, textTag = "account-offline")
                message?.let { AppCard(Modifier.showing(it)) { AppText(it.text, Modifier.announced().tagged("account-message")) } }
                val waiting = unsentWaiting
                if (withdrawing) {
                    WithdrawSection(
                        password = password,
                        passwordError = passwordError,
                        passwordFocus = passwordFocus,
                        runningTag = runningTag,
                        googleEnabled = google != null && accounts.config.googleEnabled,
                        onPassword = {
                            password = it
                            passwordError = null
                        },
                        onPasswordConfirm = { withdraw() },
                        onGoogleConfirm = { act("withdraw-google") { withdrawMessage(accounts.withdraw(null, google), current.email) } },
                        onCancel = {
                            withdrawing = false
                            password = ""
                            passwordError = null
                            message = null
                        },
                    )
                } else if (waiting == null) {
                    if (save != null) {
                        AppCard {
                            AppText("기록 내보내기", role = TextRole.Title)
                            AppText(NOTE_EXPORT, Modifier.tagged("export-note"), TextRole.Supporting)
                            AccountButton("기록 내보내기", "export", runningTag, ButtonStyle.Filled) { save(exportName) }
                        }
                    }
                    if (open != null) {
                        AppCard {
                            AppText("기록 복원", role = TextRole.Title)
                            AppText(NOTE_RESTORE, Modifier.tagged("restore-note"), TextRole.Supporting)
                            AccountButton("기록 복원", "restore", runningTag, ButtonStyle.Outlined) { open() }
                        }
                    }
                    AccountButton("로그아웃", "sign-out", runningTag, ButtonStyle.Outlined) {
                        act("sign-out") {
                            val count = unsentCount(unsent, current.userId)
                            if (count == 0) {
                                signOut()
                            } else {
                                unsentWaiting = count
                                null
                            }
                        }
                    }
                    AccountButton("계정 탈퇴", "withdraw-open", runningTag, ButtonStyle.Destructive) {
                        withdrawing = true
                        password = ""
                        message = null
                    }
                } else {
                    AppCard {
                        AppText(unsentNotice(waiting), Modifier.tagged("unsent-notice"), TextRole.Title)
                        AppText(NOTE_SIGN_OUT_ANYWAY, Modifier.tagged("sign-out-anyway-note"), TextRole.Supporting)
                        AccountButton("동기화 후 로그아웃", "sync-then-sign-out", runningTag, ButtonStyle.Filled) {
                            act("sync-then-sign-out") {
                                val left = sendForSignOut(unsent, current.userId, waiting)
                                if (left == 0) {
                                    signOut()
                                } else {
                                    unsentWaiting = left
                                    unsentLeftMessage(left)
                                }
                            }
                        }
                        AccountButton("그래도 로그아웃", "sign-out-anyway", runningTag, ButtonStyle.Outlined) { act("sign-out-anyway") { signOut() } }
                        AccountButton("로그아웃하지 않기", "sign-out-cancel", runningTag, ButtonStyle.Text) {
                            unsentWaiting = null
                            message = null
                        }
                    }
                }
            }
            is AccountState.Deleted -> {
                var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
                AppCard {
                    AppText(TITLE_DELETED, role = TextRole.Title)
                    AppText(deletedMessage(current.account), Modifier.tagged("account-deleted"))
                    if (filesLeft) StatusLine(MESSAGE_DELETED_FILES_LEFT, "deleted-files-left", failed = true)
                }
                AccountButton("확인", "deleted-ack", runningTag, ButtonStyle.Filled) {
                    act("deleted-ack") {
                        password = ""
                        filesLeft = !forgetDeleted(current.account.userId)
                        if (!filesLeft) navigator.back()
                        null
                    }
                }
            }
            AccountState.SignedOut, is AccountState.ReauthRequired -> {
                if (reauth == null) {
                    Lead("어디서나 이어지는 기록", "로그인하면 다른 기기에서도 식물 기록을 볼 수 있어요.")
                } else {
                    Notice(reauthMessage(reauth), Res.drawable.leafdam_ic_info, textTag = "reauth-message", title = TITLE_REAUTH, problem = true)
                }
                message?.let { AppCard(Modifier.showing(it)) { AppText(it.text, Modifier.announced().tagged("account-message")) } }
                AppCard {
                    LabeledField(
                        "이메일", email, "account-email-input", emailError, placeholder = "name@example.com",
                        keyboardType = KeyboardType.Email, imeAction = ImeAction.Next, onImeAction = { passwordFocus.requestFocus() },
                        autofill = ContentType.EmailAddress, enabled = !busy, focus = emailFocus,
                    ) {
                        email = it
                        emailError = null
                    }
                    LabeledField(
                        "비밀번호", password, "account-password", passwordError, helper = "6자 이상이에요.", onImeAction = { signIn() },
                        password = true, autofill = ContentType.Password, enabled = !busy, focus = passwordFocus,
                    ) {
                        password = it
                        passwordError = null
                    }
                    if (reauth == null) {
                        AccountButton("이메일로 가입", "sign-up", runningTag, ButtonStyle.Outlined) {
                            submit("sign-up", "가입") { address, secret -> accounts.signUp(address, secret) }
                        }
                    }
                }
                if (google != null && accounts.config.googleEnabled) {
                    AccountButton("Google로 로그인", "google-sign-in", runningTag, ButtonStyle.Outlined) {
                        run("google-sign-in", "Google 로그인") { accounts.signInWithGoogle(google) }
                    }
                }
                if (reauth != null) {
                    // Hides the expired account's records without signing in; they stay on this device.
                    AppText(NOTE_CONTINUE_SIGNED_OUT, Modifier.tagged("continue-signed-out-note"), TextRole.Supporting)
                    AccountButton("로그인하지 않고 계속 쓰기", "forget-account", runningTag, ButtonStyle.Outlined) {
                        act("forget-account") {
                            password = ""
                            partitions.show(Partition.Guest)
                            accounts.forgetExpiredAccount()
                            null
                        }
                    }
                }
            }
        }
    }
}

/** A button of the account screen: it turns while its own request runs and waits for any other. */
@Composable
private fun AccountButton(text: String, tag: String, runningTag: String?, style: ButtonStyle, onClick: () -> Unit) {
    ActionButton(text, tag, Modifier.fillMaxWidth(), style, enabled = runningTag == null, busy = runningTag == tag, onClick = onClick)
}

/** A count that cannot be read is not zero: the question is asked with an unknown count of at least one. */
private suspend fun unsentCount(unsent: UnsentChanges, userId: String): Int = try {
    unsent.count(userId)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    1
}

/**
 * "계정 탈퇴" (docs/withdrawal.md): what is deleted and that it cannot be undone, then the
 * re-authentication that deletes the account: the password again, or the Google account. The button
 * that goes with the password is in the screen's bar.
 */
@Composable
private fun WithdrawSection(
    password: String,
    passwordError: String?,
    passwordFocus: FocusRequester,
    runningTag: String?,
    googleEnabled: Boolean,
    onPassword: (String) -> Unit,
    onPasswordConfirm: () -> Unit,
    onGoogleConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    AppCard {
        AppText("계정 탈퇴", Modifier.tagged("withdraw-title"), TextRole.Title)
        AppText(WITHDRAW_WARNING, Modifier.tagged("withdraw-warning"), TextRole.Error)
        AppText(if (googleEnabled) WITHDRAW_REAUTH_GOOGLE else WITHDRAW_REAUTH, Modifier.tagged("withdraw-reauth"), TextRole.Supporting)
        LabeledField(
            "비밀번호", password, "withdraw-password", passwordError, onImeAction = onPasswordConfirm, password = true,
            autofill = ContentType.Password, enabled = runningTag == null, focus = passwordFocus, onValueChange = onPassword,
        )
        if (googleEnabled) AccountButton("Google 계정 확인 후 탈퇴", "withdraw-google", runningTag, ButtonStyle.Destructive, onGoogleConfirm)
        AccountButton("탈퇴하지 않기", "withdraw-cancel", runningTag, ButtonStyle.Filled, onCancel)
    }
}

/** What the account screen says after [Accounts.withdraw]; nothing once the account is deleted (the screen shows that). */
private fun withdrawMessage(outcome: AuthOutcome, email: String?): String? =
    (outcome as? AuthOutcome.Failed)?.let { withdrawProblemMessage(it.problem, email) }

/** A failed send leaves everything waiting. */
private suspend fun sendForSignOut(unsent: UnsentChanges, userId: String, waiting: Int): Int = try {
    unsent.send(userId)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    waiting
}
