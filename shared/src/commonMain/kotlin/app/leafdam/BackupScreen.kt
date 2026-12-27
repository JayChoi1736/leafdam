package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.AccountExports
import app.leafdam.data.SyncStatuses
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.EmptyState
import app.leafdam.design.Lead
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.announced
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.ui.BackupResult
import app.leafdam.ui.NOTE_EXPORT
import app.leafdam.ui.NOTE_RESTORE
import app.leafdam.ui.conflictNoticeTitle
import app.leafdam.ui.exportResult
import app.leafdam.ui.restoreResult
import app.leafdam.ui.reviveNotice
import app.leafdam.ui.signInEntry

/** How the last backup or restore of account [userId] ended. */
private data class Ended(val userId: String, val result: BackupResult, val restored: Boolean)

private val EndedSaver = listSaver<Ended?, Any>(
    save = { ended -> ended?.let { listOf(it.userId, it.result.title, it.result.text, it.result.done, it.restored) }.orEmpty() },
    restore = { saved ->
        if (saved.isEmpty()) null else Ended(saved[0] as String, BackupResult(saved[1] as String, saved[2] as String, saved[3] as Boolean), saved[4] as Boolean)
    },
)

/**
 * The signed-in account's records as one file (docs/export-format.md).
 *
 * "백업 파일 저장" opens the system "save as" picker with [exportName] and writes only that account's
 * records and photos to the picked file; nothing is sent anywhere. "백업 파일로 복원" says what it adds
 * and what it leaves, then opens the system "open" picker. The file is checked whole before anything
 * is written, rows already here stay as they are, and the restored rows wait to be sent like any
 * other change. The account may have deleted or changed what came back; once the server said so the
 * result leads to what is left to pick. Canceling a picker does nothing.
 */
@Composable
internal fun BackupScreen(
    accounts: Accounts?,
    exports: AccountExports?,
    exportName: String,
    overviews: SyncOverviews,
    sync: SyncStatuses,
    navigator: ScreenNavigator,
) {
    if (accounts == null || exports == null) return NoAccounts("백업 및 복원", navigator)
    val state by accounts.state.collectAsState()
    val requests = rememberRequests()
    var ended by rememberSaveable(stateSaver = EndedSaver) { mutableStateOf<Ended?>(null) }
    var askingRestore by rememberSaveable { mutableStateOf(false) }

    // The account is read when a picker answers: whoever is signed in then is the one saved or restored.
    fun withPicked(tag: String, uri: String?, run: suspend (userId: String, uri: String) -> BackupResult) {
        val account = accounts.state.value as? AccountState.SignedIn ?: return
        if (uri != null) requests.run(tag) { ended = Ended(account.userId, run(account.userId, uri), restored = tag == "restore") }
    }
    val save = exports.rememberSaver { target -> withPicked("export", target) { userId, uri -> exportResult(exports.write(userId, uri)) } }
    val open = exports.rememberOpener { source -> withPicked("restore", source) { userId, uri -> restoreResult(exports.restore(userId, uri)) } }

    // A backup writes on after the page is closed; a restore would end without saying how.
    val leave = leaveGuard(changed = false, busy = requests.running == "restore", navigator::back)
    val userId = when (val current = state) {
        is AccountState.SignedIn -> current.userId
        is AccountState.ReauthRequired -> current.account.userId
        AccountState.Loading, AccountState.SignedOut, is AccountState.Deleted -> null
    }
    val shownEnd = ended?.takeIf { it.userId == userId }
    val result = shownEnd?.result
    // A session that ends under a restore changes the page only once the user knows how that went.
    if (result == null && requests.running != "restore") {
        when (state) {
            AccountState.Loading -> return ScreenScaffold("백업 및 복원", leave, loading = true) {}
            is AccountState.SignedIn -> Unit
            is AccountState.ReauthRequired -> return AccountNeeded("백업 및 복원", "다시 로그인해 주세요", ACCOUNT_ONLY, "다시 로그인", navigator)
            AccountState.SignedOut, is AccountState.Deleted ->
                return AccountNeeded("백업 및 복원", "로그인이 필요해요", ACCOUNT_ONLY, signInEntry(accounts.config.canJoin), navigator)
        }
    }
    PageSwitch(result, kind = { if (it == null) "ask" else "result" }) { shown ->
        if (shown != null) {
            val overview = if (userId != null && shown.done && shownEnd?.restored != false) syncOverview(overviews, userId, sync) else null
            ResultPage(shown, overview?.checks.orEmpty().filter { it.conflicts > 0 }, leave, onPick = { navigator.open(it.opens) }) { ended = null }
        } else {
            ScreenScaffold("백업 및 복원", leave) {
                Lead("기록을 파일로 보관해요", "지금 로그인한 계정의 기록만 다뤄요.")
                AppCard {
                    AppText("백업 파일 저장", role = TextRole.Section)
                    AppText(NOTE_EXPORT, Modifier.tagged("export-note"), TextRole.Supporting)
                    RequestButton("저장할 위치 고르기", "저장하는 중", "export", requests, ButtonStyle.Filled) { save(exportName) }
                }
                AppCard {
                    AppText("백업 파일로 복원", role = TextRole.Section)
                    AppText("백업 파일에 있는 기록 중 이 계정에 없는 것만 더해요.", role = TextRole.Supporting)
                    RequestButton("백업 파일 고르기", "복원하는 중", "restore", requests, ButtonStyle.Outlined) { askingRestore = true }
                }
            }
        }
    }
    if (askingRestore) {
        ConfirmDialog(
            title = "백업 파일에서 기록을 불러올까요?",
            text = NOTE_RESTORE,
            confirm = DialogAction("복원할 파일 고르기", "restore-pick") {
                askingRestore = false
                open()
            },
            dismiss = DialogAction("복원하지 않기", "restore-dismiss") { askingRestore = false },
            textTag = "restore-note",
            destructive = false,
        )
    }
}

private const val ACCOUNT_ONLY = "로그인한 계정의 기록만 저장하거나 복원할 수 있어요."

/** [toPick]: the plants with records to compare, which the restore left to the user. */
@Composable
private fun ResultPage(result: BackupResult, toPick: List<PlantCheck>, onBack: () -> Unit, onPick: (PlantCheck) -> Unit, onDone: () -> Unit) =
    ScreenScaffold("백업 및 복원", onBack) {
        val scene = if (result.done) Res.drawable.leafdam_scene_all_done else Res.drawable.leafdam_scene_problem
        EmptyState(
            result.title, result.text, "backup-result", scene, supportingTag = "account-message", news = true,
            details = {
                if (toPick.isNotEmpty()) {
                    val revivable = toPick.count { it.revivable }
                    val text = if (revivable > 0) reviveNotice(revivable) else "${conflictNoticeTitle(toPick.sumOf { it.conflicts })}이 있어요."
                    AppText(text, Modifier.fillMaxWidth().announced().tagged("backup-conflicts"), TextRole.Strong, align = TextAlign.Center)
                }
            },
        ) {
            val first = toPick.firstOrNull { it.revivable } ?: toPick.firstOrNull()
            if (first != null) ActionButton("확인할 기록 보기", "backup-open-conflicts", it, ButtonStyle.Filled) { onPick(first) }
            val done = if (result.done) "확인" else "돌아가기"
            ActionButton(done, "backup-done", it, if (first == null) ButtonStyle.Filled else ButtonStyle.Text, onClick = onDone)
        }
    }
