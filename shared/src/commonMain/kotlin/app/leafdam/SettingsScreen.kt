package app.leafdam

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.design.AppCard
import app.leafdam.design.BottomSheet
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceRows
import app.leafdam.design.Hairline
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MenuRow
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.ThemeMode
import app.leafdam.design.ThemeSetting
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_account
import app.leafdam.resources.leafdam_ic_bell
import app.leafdam.resources.leafdam_ic_theme
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    accounts: Accounts?,
    notifications: NotificationUi,
    theme: ThemeSetting,
    navigator: ScreenNavigator,
    forgetDeleted: suspend (String) -> Boolean,
) {
    var choosingTheme by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold("설정") {
        if (accounts != null) {
            AccountNotice(accounts, navigator, forgetDeleted)
            AccountRow(accounts, navigator)
        }
        SectionHead("앱")
        AppCard(padding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.xs)) {
            MenuRow(
                Res.drawable.leafdam_ic_bell,
                "물주기 알림",
                "notification-settings",
                supporting = if (notifications.blocked) "휴대폰 설정에서 꺼져 있어요" else "켜져 있어요",
                supportingTag = "notification-state",
                onClick = notifications.onOpenSettings,
            )
            Hairline()
            MenuRow(Res.drawable.leafdam_ic_theme, "화면 모드", "theme-mode", themeLabel(theme.mode), "theme-current") { choosingTheme = true }
        }
    }
    if (choosingTheme) ThemeSheet(theme) { choosingTheme = false }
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

@Composable
private fun AccountRow(accounts: Accounts, navigator: ScreenNavigator) {
    val state by accounts.state.collectAsState()
    val (title, supporting) = when (val current = state) {
        AccountState.SignedOut -> "로그인 · 가입" to "로그인하면 다른 기기에서도 기록을 볼 수 있어요"
        is AccountState.SignedIn -> (current.email ?: "이메일 없는 계정") to if (current.offline) MESSAGE_ACCOUNT_OFFLINE else "로그인되어 있어요"
        AccountState.Loading, is AccountState.ReauthRequired, is AccountState.Deleted -> return
    }
    SectionHead("계정")
    AppCard(padding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.xs)) {
        MenuRow(Res.drawable.leafdam_ic_account, title, "open-account", supporting, "account-summary") { navigator.open(Screen.Account) }
    }
}
