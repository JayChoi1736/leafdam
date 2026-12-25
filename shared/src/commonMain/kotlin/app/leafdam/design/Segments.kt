package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_check

/** Two or three short answers side by side, for what changes the rest of the page. */
@Composable
internal fun <T> SegmentedChoice(choices: List<Choice<T>>, picked: T, enabled: Boolean = true, onPick: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(shape).background(colors.surfaceContainerHighest).padding(Spacing.xs).selectableGroup(),
        Arrangement.spacedBy(Spacing.xs),
    ) {
        choices.forEach { choice ->
            val isPicked = choice.value == picked
            val interaction = remember { MutableInteractionSource() }
            Row(
                Modifier.weight(1f).fillMaxHeight().defaultMinSize(minHeight = Dimens.touchTarget).clip(MaterialTheme.shapes.small)
                    .background(if (isPicked) colors.surface else Color.Transparent)
                    .then(if (isPicked) Modifier.border(Dimens.emphasis, colors.primary, MaterialTheme.shapes.small) else Modifier)
                    .focusRing(interaction, MaterialTheme.shapes.small)
                    .selectable(isPicked, interaction, ripple(), enabled = enabled, role = Role.RadioButton) { onPick(choice.value) }
                    .testTag(choice.tag).padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                Arrangement.spacedBy(Spacing.xs, Alignment.CenterHorizontally),
                Alignment.CenterVertically,
            ) {
                if (isPicked) AppIcon(Res.drawable.leafdam_ic_check, tint = colors.onPrimaryContainer, size = 18.dp)
                AppText(
                    choice.text,
                    role = if (isPicked) TextRole.Strong else TextRole.Body,
                    color = if (isPicked) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    align = TextAlign.Center,
                )
            }
        }
    }
}
