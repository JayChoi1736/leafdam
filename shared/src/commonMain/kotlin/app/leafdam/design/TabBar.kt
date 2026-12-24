package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource

internal class TabItem(val icon: DrawableResource, val label: String, val tag: String, val selected: Boolean, val onClick: () -> Unit)

@Composable
internal fun TabBar(items: List<TabItem>) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surface)) {
        Hairline()
        Row(
            Modifier.fillMaxWidth().selectableGroup()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(Spacing.xs),
        ) {
            items.forEach { item ->
                val interaction = remember { MutableInteractionSource() }
                val content = if (item.selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                Column(
                    Modifier.weight(1f).defaultMinSize(minHeight = Dimens.tabBar).clip(MaterialTheme.shapes.medium)
                        .focusRing(interaction, MaterialTheme.shapes.medium)
                        .selectable(item.selected, interaction, ripple(), role = Role.Tab, onClick = item.onClick)
                        .tagged(item.tag),
                    Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                    Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(64.dp, 30.dp).clip(Corners.pill).background(if (item.selected) colors.primaryContainer else Color.Transparent),
                        Alignment.Center,
                    ) { AppIcon(item.icon, tint = content) }
                    AppText(item.label, role = TextRole.Caption, color = content, align = TextAlign.Center)
                }
            }
        }
    }
}
