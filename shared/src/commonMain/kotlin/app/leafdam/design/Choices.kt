package app.leafdam.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_check

internal class Choice<T>(val value: T, val text: String, val tag: String, val description: String? = null)

@Composable
internal fun <T> ChoiceChips(
    choices: List<Choice<T>>,
    picked: T?,
    enabled: Boolean = true,
    onPick: (T) -> Unit,
) {
    FlowRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        choices.forEach { choice -> Chip(choice.text, choice.tag, choice.value == picked, enabled, choice.description) { onPick(choice.value) } }
    }
}

@Composable
internal fun Chip(
    text: String,
    tag: String,
    picked: Boolean,
    enabled: Boolean = true,
    description: String? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val content = if (enabled) colors.onPrimaryContainer else colors.onSurfaceVariant
    Row(
        Modifier.defaultMinSize(Dimens.touchTarget, Dimens.touchTarget).clip(Corners.pill)
            .background(if (picked) colors.primaryContainer else colors.surface)
            .border(BorderStroke(if (picked) Dimens.emphasis else Dimens.hairline, if (picked) colors.primary else colors.outline), Corners.pill)
            .focusRing(interaction, Corners.pill)
            .selectable(picked, interaction, ripple(), enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { if (description != null) contentDescription = description }
            .testTag(tag).padding(horizontal = 14.dp, vertical = Spacing.sm),
        Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        Alignment.CenterVertically,
    ) {
        if (picked) AppIcon(Res.drawable.leafdam_ic_check, tint = content, size = 18.dp)
        AppText(text, role = TextRole.Supporting, color = content)
    }
}

/** One answer per line, for answers that need a word of explanation. */
@Composable
internal fun <T> ChoiceRows(choices: List<Pair<Choice<T>, String?>>, picked: T?, enabled: Boolean = true, onPick: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(Spacing.sm)) {
        choices.forEach { (choice, supporting) ->
            val isPicked = choice.value == picked
            val interaction = remember { MutableInteractionSource() }
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 58.dp).clip(MaterialTheme.shapes.medium)
                    .background(if (isPicked) colors.primaryContainer else colors.surface)
                    .border(
                        if (isPicked) Dimens.emphasis else Dimens.hairline,
                        if (isPicked) colors.primary else colors.outlineVariant,
                        MaterialTheme.shapes.medium,
                    )
                    .focusRing(interaction, MaterialTheme.shapes.medium)
                    .selectable(isPicked, interaction, ripple(), enabled = enabled, role = Role.RadioButton) { onPick(choice.value) }
                    .testTag(choice.tag).padding(horizontal = Spacing.lg, vertical = Spacing.md),
                Arrangement.spacedBy(Spacing.md),
                Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    AppText(choice.text, role = TextRole.Strong, color = if (isPicked) colors.onPrimaryContainer else colors.onSurface)
                    if (supporting != null) {
                        AppText(supporting, role = TextRole.Supporting, color = if (isPicked) colors.onPrimaryContainer else colors.onSurfaceVariant)
                    }
                }
                if (isPicked) AppIcon(Res.drawable.leafdam_ic_check, tint = colors.onPrimaryContainer)
            }
        }
    }
}

/**
 * Something that is on or off. The switch shows [checked] as it really is and never moves ahead of
 * it; [onToggle] asks for the change. The whole row is the switch for touch and screen readers.
 */
@Composable
internal fun SwitchRow(title: String, supporting: String, checked: Boolean, tag: String, onToggle: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 58.dp).clip(MaterialTheme.shapes.small)
            .focusRing(interaction, MaterialTheme.shapes.small)
            .toggleable(checked, interaction, ripple(), role = Role.Switch, onValueChange = onToggle)
            .testTag(tag).padding(vertical = Spacing.sm),
        Arrangement.spacedBy(Spacing.md),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            AppText(title, role = TextRole.Strong)
            AppText(supporting, role = TextRole.Supporting)
        }
        Switch(
            checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.onPrimary,
                checkedTrackColor = colors.primary,
                uncheckedThumbColor = colors.outline,
                uncheckedTrackColor = colors.surface,
                uncheckedBorderColor = colors.outline,
            ),
        )
    }
}
