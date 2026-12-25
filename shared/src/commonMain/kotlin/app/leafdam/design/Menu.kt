package app.leafdam.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_more
import org.jetbrains.compose.resources.DrawableResource

internal class MenuAction(val text: String, val tag: String, val icon: DrawableResource, val destructive: Boolean = false, val run: () -> Unit)

/** The app bar's button for what a screen can do besides its main thing. Back and a tap outside close the menu. */
@Composable
internal fun OverflowMenu(label: String, tag: String, actions: List<MenuAction>) {
    var open by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        IconAction(Res.drawable.leafdam_ic_more, label, tag) { open = true }
        DropdownMenu(
            open,
            onDismissRequest = { open = false },
            offset = DpOffset(-Spacing.sm, 0.dp),
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            border = BorderStroke(Dimens.hairline, colors.outlineVariant),
        ) {
            actions.forEach { action ->
                val color = if (action.destructive) colors.error else colors.onSurface
                DropdownMenuItem(
                    text = { AppText(action.text, role = TextRole.Strong, color = color) },
                    onClick = {
                        open = false
                        action.run()
                    },
                    modifier = Modifier.defaultMinSize(minWidth = 200.dp, minHeight = Dimens.touchTarget)
                        .semantics { role = Role.Button }.tagged(action.tag),
                    leadingIcon = { AppIcon(action.icon, tint = color) },
                    contentPadding = PaddingValues(horizontal = Spacing.xl, vertical = Spacing.sm),
                )
            }
        }
    }
}
