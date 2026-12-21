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
import app.leafdam.data.AccountExports
import app.leafdam.data.AccountPartitions
import app.leafdam.data.Partition
import app.leafdam.data.UnsentChanges
import app.leafdam.ui.ERROR_PASSWORD
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SIGNED_OUT
import app.leafdam.ui.MIN_PASSWORD_LENGTH
import app.leafdam.ui.NOTE_CONTINUE_SIGNED_OUT
import app.leafdam.ui.NOTE_EXPORT
import app.leafdam.ui.NOTE_RESTORE
import app.leafdam.ui.NOTE_SIGN_OUT_ANYWAY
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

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
 * The account line on the home screen: sign-in entry, the signed-in address, the re-auth or deletion
 * notice. [forgetDeleted] answers false while a photo file of the deleted account is left; the
 * notice then stays and says so.
 */
@Composable
internal fun AccountSummary(accounts: Accounts, navigator: Navigator, forgetDeleted: suspend (String) -> Boolean) {
    val state by accounts.state.collectAsState()
    val scope = rememberCoroutineScope()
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
        is AccountState.Deleted -> {
            var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
            BasicText(deletedMessage(current.account), Modifier.testTag("account-deleted-notice"), style = ErrorStyle)
            if (filesLeft) BasicText(MESSAGE_DELETED_FILES_LEFT, Modifier.testTag("deleted-files-left"), style = ErrorStyle)
            ActionButton("확인", "deleted-ack") { scope.launch { filesLeft = !forgetDeleted(current.account.userId) } }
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
 * Restoring (docs/export-format.md): with [exports] set, a signed-in account also gets "기록 복원하기",
 * which opens the system "open" picker and restores the picked export into that account. The file is
 * checked whole before anything is written, rows already here stay as they are, and the restored
 * rows wait in the change queue like any other change. Canceling the picker restores nothing; the
 * picked file is only read.
 */
@Composable
internal fun AccountScreen(
    accounts: Accounts?,
    google: GoogleIdTokens?,
    navigator: Navigator,
    partitions: AccountPartitions,
    unsent: UnsentChanges,
    forgetDeleted: suspend (String) -> Boolean = { true },
    exports: AccountExports? = null,
    exportName: String = "",
) {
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
    val signedIn = state as? AccountState.SignedIn
    // Unsent changes of the signed-in account while the sign-out question is open; null when closed.
    var unsentWaiting by rememberSaveable(signedIn?.userId) { mutableStateOf<Int?>(null) }
    // The account deletion section is open.
    var withdrawing by rememberSaveable(signedIn?.userId) { mutableStateOf(false) }
    LaunchedEffect(reauth) {
        if (reauth?.email != null) email = reauth.email
    }

    /** Runs [block] once at a time and shows the message it returns. */
    fun act(block: suspend () -> String?) {
        if (busy) return // a second tap before the first request ends is dropped
        busy = true
        message = null
        scope.launch {
            message = block()
            busy = false
        }
    }

    fun run(action: String, block: suspend () -> AuthOutcome) = act {
        val outcome = block()
        if (outcome == AuthOutcome.SignedIn) {
            password = ""
            if (navigator.current == Screen.Account) navigator.back()
        }
        when (outcome) {
            AuthOutcome.SignedIn -> null
            is AuthOutcome.ConfirmationSent -> confirmationSentMessage(outcome.email)
            AuthOutcome.SignedOut -> MESSAGE_SIGNED_OUT
            AuthOutcome.Deleted -> null
            is AuthOutcome.Failed -> authProblemMessage(outcome.problem, action, reauth)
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

    // The account is read when the picker answers: whoever is signed in then is the one exported.
    val save = exports?.rememberSaver { uri ->
        val target = uri ?: return@rememberSaver
        val account = accounts.state.value as? AccountState.SignedIn ?: return@rememberSaver
        act { exportMessage(exports.write(account.userId, target)) }
    }

    // As with the export, the account is read when the picker answers.
    val open = exports?.rememberOpener { uri ->
        val source = uri ?: return@rememberOpener
        val account = accounts.state.value as? AccountState.SignedIn ?: return@rememberOpener
        act { restoreMessage(exports.restore(account.userId, source)) }
    }

    /** Hides the account's records first, then ends the session. */
    suspend fun signOut(): String {
        partitions.show(Partition.Guest)
        password = ""
        unsentWaiting = null
        accounts.signOut(google)
        return MESSAGE_SIGNED_OUT
    }

    ScreenColumn {
        when (val current = state) {
            AccountState.Loading -> Title("계정")
            is AccountState.SignedIn -> {
                Title("계정")
                BasicText("로그인한 계정: ${current.email ?: "이메일 없는 계정"}", Modifier.testTag("account-email"), style = BodyStyle)
                if (current.offline) BasicText(MESSAGE_ACCOUNT_OFFLINE, Modifier.testTag("account-offline"), style = SecondaryStyle)
                message?.let { BasicText(it, Modifier.testTag("account-message"), style = BodyStyle) }
                val waiting = unsentWaiting
                if (withdrawing) {
                    WithdrawSection(
                        password = password,
                        passwordError = passwordError,
                        busy = busy,
                        googleEnabled = google != null && accounts.config.googleEnabled,
                        onPassword = {
                            password = it
                            passwordError = null
                        },
                        onPasswordConfirm = {
                            passwordError = if (password.length >= MIN_PASSWORD_LENGTH) null else ERROR_PASSWORD
                            if (passwordError == null) {
                                act { withdrawMessage(accounts.withdraw(password, null), current.email).also { password = "" } }
                            }
                        },
                        onGoogleConfirm = { act { withdrawMessage(accounts.withdraw(null, google), current.email) } },
                        onCancel = {
                            withdrawing = false
                            password = ""
                            passwordError = null
                            message = null
                        },
                    )
                } else if (waiting == null) {
                    ActionButton("로그아웃", "sign-out", enabled = !busy) {
                        act {
                            val count = unsentCount(unsent, current.userId)
                            if (count == 0) {
                                signOut()
                            } else {
                                unsentWaiting = count
                                null
                            }
                        }
                    }
                    if (save != null) {
                        ActionButton("기록 내보내기", "export", enabled = !busy) { save(exportName) }
                        BasicText(NOTE_EXPORT, Modifier.testTag("export-note"), style = SecondaryStyle)
                    }
                    if (open != null) {
                        ActionButton("기록 복원하기", "restore", enabled = !busy) { open() }
                        BasicText(NOTE_RESTORE, Modifier.testTag("restore-note"), style = SecondaryStyle)
                    }
                    ActionButton("계정 탈퇴", "withdraw-open", enabled = !busy) {
                        withdrawing = true
                        password = ""
                        message = null
                    }
                } else {
                    BasicText(unsentNotice(waiting), Modifier.testTag("unsent-notice"), style = BodyStyle)
                    ActionButton("동기화 후 로그아웃", "sync-then-sign-out", enabled = !busy, primary = true) {
                        act {
                            val left = sendForSignOut(unsent, current.userId, waiting)
                            if (left == 0) {
                                signOut()
                            } else {
                                unsentWaiting = left
                                unsentLeftMessage(left)
                            }
                        }
                    }
                    BasicText(NOTE_SIGN_OUT_ANYWAY, Modifier.testTag("sign-out-anyway-note"), style = SecondaryStyle)
                    ActionButton("그래도 로그아웃", "sign-out-anyway", enabled = !busy) { act { signOut() } }
                    ActionButton("로그아웃하지 않기", "sign-out-cancel", enabled = !busy) {
                        unsentWaiting = null
                        message = null
                    }
                }
            }
            is AccountState.Deleted -> {
                var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
                Title("계정 삭제됨")
                BasicText(deletedMessage(current.account), Modifier.testTag("account-deleted"), style = BodyStyle)
                if (filesLeft) BasicText(MESSAGE_DELETED_FILES_LEFT, Modifier.testTag("deleted-files-left"), style = ErrorStyle)
                ActionButton("확인", "deleted-ack", enabled = !busy, primary = true) {
                    act {
                        password = ""
                        filesLeft = !forgetDeleted(current.account.userId)
                        if (!filesLeft && navigator.current == Screen.Account) navigator.back()
                        null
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
                    // Hides the expired account's records without signing in; they stay on this device.
                    BasicText(NOTE_CONTINUE_SIGNED_OUT, Modifier.testTag("continue-signed-out-note"), style = SecondaryStyle)
                    ActionButton("로그인하지 않고 계속 쓰기", "forget-account", enabled = !busy) {
                        act {
                            partitions.show(Partition.Guest)
                            accounts.forgetExpiredAccount()
                            null
                        }
                    }
                }
            }
        }
        ActionButton("목록으로", "back") { navigator.back() }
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

/**
 * "계정 탈퇴" (docs/withdrawal.md): what is deleted and that it cannot be undone, then the
 * re-authentication that deletes the account: the password again, or the Google account.
 */
@Composable
private fun WithdrawSection(
    password: String,
    passwordError: String?,
    busy: Boolean,
    googleEnabled: Boolean,
    onPassword: (String) -> Unit,
    onPasswordConfirm: () -> Unit,
    onGoogleConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    BasicText("계정 탈퇴", Modifier.testTag("withdraw-title"), style = BodyStyle)
    BasicText(WITHDRAW_WARNING, Modifier.testTag("withdraw-warning"), style = ErrorStyle)
    BasicText(if (googleEnabled) WITHDRAW_REAUTH_GOOGLE else WITHDRAW_REAUTH, Modifier.testTag("withdraw-reauth"), style = SecondaryStyle)
    LabeledField("비밀번호", password, "withdraw-password", passwordError, password = true, onValueChange = onPassword)
    ActionButton("비밀번호 확인 후 탈퇴", "withdraw-confirm", enabled = !busy, onClick = onPasswordConfirm)
    if (googleEnabled) ActionButton("Google 계정 확인 후 탈퇴", "withdraw-google", enabled = !busy, onClick = onGoogleConfirm)
    ActionButton("탈퇴하지 않기", "withdraw-cancel", enabled = !busy, primary = true, onClick = onCancel)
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
