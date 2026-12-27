package app.leafdam

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.SyncStatuses
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.BottomSheet
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceRows
import app.leafdam.design.Hairline
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MenuRow
import app.leafdam.design.Notice
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.SwitchRow
import app.leafdam.design.ThemeMode
import app.leafdam.design.ThemeSetting
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_account
import app.leafdam.resources.leafdam_ic_backup
import app.leafdam.resources.leafdam_ic_bell
import app.leafdam.resources.leafdam_ic_cloud
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_ic_theme
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.NO_EMAIL
import app.leafdam.ui.signInEntry
import kotlinx.coroutines.launch

/** 설정: the account and its records, how the app behaves on this device, and what is kept or read about it. */
@Composable
internal fun SettingsScreen(
    accounts: Accounts?,
    notifications: NotificationUi,
    theme: ThemeSetting,
    navigator: ScreenNavigator,
    overviews: SyncOverviews,
    sync: SyncStatuses,
    canBackUp: Boolean,
    forgetDeleted: suspend (String) -> Boolean,
) {
    var choosingTheme by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold("설정") {
        Lead("잎담을 내게 맞게", "기록과 앱 사용 환경을 관리해요.")
        if (accounts != null) AccountNotice(accounts, navigator, forgetDeleted)
        if (accounts != null) AccountRows(accounts, navigator, overviews, sync)
        RowsCard {
            MenuRow(
                Res.drawable.leafdam_ic_bell,
                "알림",
                "notification-settings",
                if (notifications.blocked) "물주기 알림이 꺼져 있어요" else "물주기 알림이 켜져 있어요",
                "notification-state",
            ) { navigator.open(Screen.Notifications) }
            Hairline()
            MenuRow(Res.drawable.leafdam_ic_theme, "화면 모드", "theme-mode", themeLabel(theme.mode), "theme-current") { choosingTheme = true }
        }
        RowsCard {
            if (canBackUp) {
                MenuRow(Res.drawable.leafdam_ic_backup, "백업 및 복원", "open-backup", "기록을 파일로 저장하거나 되살려요") { navigator.open(Screen.Backup) }
                Hairline()
            }
            MenuRow(Res.drawable.leafdam_ic_info, "앱 정보", "open-about", "버전과 오픈소스 라이선스") { navigator.open(Screen.About) }
        }
    }
    if (choosingTheme) ThemeSheet(theme) { choosingTheme = false }
}

@Composable
internal fun RowsCard(content: @Composable ColumnScope.() -> Unit) =
    AppCard(padding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.xs), content = content)

/** An account that needs the user has [AccountNotice] in place of its row. */
@Composable
private fun AccountRows(accounts: Accounts, navigator: ScreenNavigator, overviews: SyncOverviews, sync: SyncStatuses) {
    val state by accounts.state.collectAsState()
    if (state is AccountState.Deleted) return
    val signedIn = state as? AccountState.SignedIn
    val summary = when {
        signedIn != null -> if (signedIn.offline) "지금은 로그인 상태를 확인할 수 없어요" else null
        state == AccountState.SignedOut -> signInEntry(accounts.config.canJoin)
        else -> "로그인 상태를 확인하고 있어요"
    }
    RowsCard {
        if (state !is AccountState.ReauthRequired) {
            MenuRow(Res.drawable.leafdam_ic_account, "계정", "open-account", summary, "account-summary", email = signedIn?.let { it.email ?: NO_EMAIL }) {
                navigator.open(Screen.Account)
            }
            Hairline()
        }
        val records = when (val current = state) {
            is AccountState.SignedIn -> syncLine(syncOverview(overviews, current.userId, sync))
            is AccountState.ReauthRequired -> "다시 로그인하면 이어서 맞춰요"
            else -> SYNC_PURPOSE
        }
        MenuRow(Res.drawable.leafdam_ic_cloud, "동기화", "open-sync", records, "sync-summary") { navigator.open(Screen.Sync) }
    }
}

private fun themeLabel(mode: ThemeMode): String = when (mode) {
    ThemeMode.SYSTEM -> "시스템 설정"
    ThemeMode.LIGHT -> "밝게"
    ThemeMode.DARK -> "어둡게"
}

/** Picking a mode shows it at once and closes the sheet; a mode that could not be stored goes back. */
@Composable
private fun ThemeSheet(theme: ThemeSetting, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    var saving by remember { mutableStateOf(false) }
    BottomSheet("화면 모드", "theme-sheet", onDismiss, "이 기기에서만 바뀌어요.") { close ->
        val choices = ThemeMode.entries.map { mode ->
            Choice(mode, themeLabel(mode), "theme-${mode.name.lowercase()}") to if (mode == ThemeMode.SYSTEM) "휴대폰의 화면 모드를 따라요" else null
        }
        ChoiceRows(choices, theme.mode, enabled = !saving) { mode ->
            if (saving) return@ChoiceRows
            saving = true
            scope.launch {
                if (!theme.choose(mode)) snackbars.show(MESSAGE_SAVE_FAILED)
                close {}
            }
        }
    }
}

/** Whether watering reminders can be shown, as Android has it. Only the system's settings change that, so the switch leads there. */
@Composable
internal fun NotificationsScreen(notifications: NotificationUi, navigator: ScreenNavigator) = ScreenScaffold("알림", navigator::back) {
    Lead("물 줄 때 알려 드려요", "물주기 일정이 있는 식물만 알려 드려요.")
    AppCard {
        SwitchRow(
            "물주기 알림",
            if (notifications.blocked) "꺼져 있어요. 휴대폰 설정에서 켤 수 있어요." else "켜져 있어요. 휴대폰 설정에서 끌 수 있어요.",
            !notifications.blocked,
            "notification-switch",
        ) { notifications.onOpenSettings() }
        ActionButton("알림 설정 열기", "open-notification-settings", Modifier.fillMaxWidth(), ButtonStyle.Outlined, onClick = notifications.onOpenSettings)
    }
    if (notifications.settingsMissing) {
        Notice(
            "알림 설정을 열 수 없어요. 휴대폰의 설정 앱에서 잎담을 찾아 주세요.",
            Res.drawable.leafdam_ic_info,
            textTag = "notification-settings-missing",
            problem = true,
            news = true,
        )
    }
    Notice("알림을 꺼도 일정은 남아요. 오늘 탭에서 언제든 확인할 수 있어요.", Res.drawable.leafdam_ic_info)
}
