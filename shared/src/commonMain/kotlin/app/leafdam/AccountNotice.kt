package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.design.Notice
import app.leafdam.design.NoticeAction
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.ui.MESSAGE_DELETED
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.TITLE_DELETED
import app.leafdam.ui.TITLE_REAUTH
import app.leafdam.ui.reauthMessage
import kotlinx.coroutines.launch

/**
 * What about the account needs the user, on 오늘 and in the settings: signing in again after the
 * session ended, or that the account was deleted. [forgetDeleted] answers false while a photo file
 * of the deleted account is left; the notice then stays and says so.
 */
@Composable
internal fun AccountNotice(accounts: Accounts, navigator: ScreenNavigator, forgetDeleted: suspend (String) -> Boolean) {
    val state by accounts.state.collectAsState()
    val scope = rememberCoroutineScope()
    when (val current = state) {
        AccountState.Loading, AccountState.SignedOut, is AccountState.SignedIn -> Unit
        is AccountState.ReauthRequired ->
            Notice(reauthMessage(current.account), Res.drawable.leafdam_ic_info, textTag = "reauth-notice", title = TITLE_REAUTH, email = current.account.email) {
                NoticeAction("다시 로그인", "open-account") { navigator.open(Screen.Account) }
            }
        is AccountState.Deleted -> {
            var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
            var busy by remember(current.account.userId) { mutableStateOf(false) }
            Notice(
                if (filesLeft) MESSAGE_DELETED_FILES_LEFT else MESSAGE_DELETED,
                Res.drawable.leafdam_ic_info,
                textTag = if (filesLeft) "deleted-files-left" else "account-deleted-notice",
                title = TITLE_DELETED,
                problem = filesLeft,
                news = filesLeft,
                email = current.account.email,
            ) {
                NoticeAction("확인", "deleted-ack", busy) {
                    if (busy) return@NoticeAction
                    busy = true
                    scope.launch {
                        filesLeft = !forgetDeleted(current.account.userId)
                        busy = false
                    }
                }
            }
        }
    }
}
