package app.leafdam.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource

/** [DestructiveFilled] is the main button of a page whose one purpose is something that cannot be undone. */
internal enum class ButtonStyle { Filled, Outlined, Text, Destructive, DestructiveFilled }

/** From the edge of a button that stands alone to its words. */
internal val ButtonInset = 14.dp

private class ButtonLook(val container: Color, val content: Color, val border: Color?)

@Composable
private fun buttonLook(style: ButtonStyle, enabled: Boolean): ButtonLook {
    val colors = MaterialTheme.colorScheme
    return when {
        !enabled && style == ButtonStyle.Text -> ButtonLook(Color.Transparent, colors.onSurfaceVariant, null)
        !enabled -> ButtonLook(colors.surfaceContainerHighest, colors.onSurfaceVariant, null)
        else -> when (style) {
            ButtonStyle.Filled -> ButtonLook(colors.primary, colors.onPrimary, null)
            ButtonStyle.Outlined -> ButtonLook(colors.surface, colors.onPrimaryContainer, colors.outline)
            ButtonStyle.Text -> ButtonLook(Color.Transparent, colors.onPrimaryContainer, null)
            ButtonStyle.Destructive -> ButtonLook(colors.surface, colors.error, colors.error)
            ButtonStyle.DestructiveFilled -> ButtonLook(colors.error, colors.surface, null)
        }
    }
}

internal fun Modifier.focusRing(interaction: MutableInteractionSource, shape: Shape = RectangleShape): Modifier = composed {
    val focused by interaction.collectIsFocusedAsState()
    if (focused) border(Dimens.emphasis, MaterialTheme.colorScheme.primary, shape) else this
}

/**
 * A button. While [busy] it shows a turning mark next to [text] and takes no second tap; the caller
 * puts the verb of what is going on into [text] ("저장 중"). [locked] takes no tap for a moment either,
 * without a change of color. [description] replaces [text] for screen readers when the text alone
 * does not say what it acts on. [trailing] is a small mark after the words.
 */
@Composable
internal fun ActionButton(
    text: String,
    tag: String,
    modifier: Modifier = Modifier,
    style: ButtonStyle = ButtonStyle.Text,
    icon: DrawableResource? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    locked: Boolean = false,
    description: String? = null,
    trailing: DrawableResource? = null,
    onClick: () -> Unit,
) {
    val look = buttonLook(style, enabled && !busy)
    val inGroup = LocalInButtonGroup.current
    val shape = MaterialTheme.shapes.medium
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier.defaultMinSize(Dimens.touchTarget, Dimens.touchTarget)
            .clip(shape)
            .background(look.container)
            .then(if (look.border != null) Modifier.border(BorderStroke(Dimens.hairline, look.border), shape) else Modifier)
            .focusRing(interaction, shape)
            .clickable(interaction, ripple(), enabled = enabled && !busy && !locked, role = Role.Button, onClick = onClick)
            .semantics {
                if (description != null) contentDescription = description
                if (busy) stateDescription = "처리 중"
            }
            .testTag(tag)
            .padding(horizontal = if (inGroup) Spacing.sm else ButtonInset, vertical = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Between other buttons the mark covers the words, so the button does not grow.
        val covered = busy && inGroup && icon == null
        if (busy && !covered) TurningMark(look.content) else if (icon != null) AppIcon(icon, tint = look.content, size = 20.dp)
        val words = if (description != null) Modifier.clearAndSetSemantics {} else Modifier
        Box(Modifier.weight(1f, fill = false), Alignment.Center) {
            AppText(text, words, TextRole.Strong, if (covered) Color.Transparent else look.content, TextAlign.Center)
            if (covered) TurningMark(look.content)
        }
        if (trailing != null) AppIcon(trailing, tint = look.content, size = 16.dp)
    }
}

@Composable
internal fun TurningMark(color: Color, size: Dp = 20.dp) {
    CircularProgressIndicator(Modifier.size(size), color = color, strokeWidth = Dimens.emphasis, trackColor = Color.Transparent)
}

/** A 48dp button that is only an icon, so [label] is all a screen reader gets. [shift] moves the icon off its middle. */
@Composable
internal fun IconAction(
    icon: DrawableResource,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interaction: MutableInteractionSource = remember { MutableInteractionSource() },
    shift: Dp = 0.dp,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.size(Dimens.touchTarget).clip(CircleShape).focusRing(interaction, CircleShape)
            .clickable(interaction, ripple(), enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, Modifier.offset(x = shift), if (enabled) colors.onSurface else colors.outlineVariant)
    }
}

/** Whether a button stands between others: it is then narrower and keeps its width while busy. */
internal val LocalInButtonGroup = staticCompositionLocalOf { false }

/** Buttons side by side, all equally wide; one under the other when the words of one do not fit. */
@Composable
internal fun ButtonGroup(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout({ CompositionLocalProvider(LocalInButtonGroup provides true, content = content) }, modifier.fillMaxWidth()) { buttons, constraints ->
        val gap = Spacing.sm.roundToPx()
        val width = constraints.maxWidth
        val share = (width - gap * (buttons.size - 1)) / buttons.size
        val stacked = buttons.any { it.maxIntrinsicWidth(Constraints.Infinity) > share }
        val placed = buttons.map { it.measure(Constraints.fixedWidth(if (stacked) width else share)) }
        val height = if (stacked) placed.sumOf { it.height } + gap * (placed.size - 1) else placed.maxOf { it.height }
        layout(width, height) {
            var next = 0
            placed.forEach {
                if (stacked) it.placeRelative(0, next) else it.placeRelative(next, (height - it.height) / 2)
                next += gap + if (stacked) it.height else it.width
            }
        }
    }
}
