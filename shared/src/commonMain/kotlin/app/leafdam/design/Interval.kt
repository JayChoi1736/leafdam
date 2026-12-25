package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_add
import app.leafdam.resources.leafdam_ic_minus
import app.leafdam.ui.IntervalChoices
import app.leafdam.ui.intervalName
import app.leafdam.ui.intervalSummary
import kotlinx.coroutines.delay

private const val HOLD_BEFORE_REPEAT_MILLIS = 450L
private const val REPEAT_MILLIS = 70L

/**
 * How often something is due: the usual intervals one tap away, any other in a sheet, and what the
 * choice means together with [nextDueEpochDay]. A day that is already picked never moves with it.
 */
@Composable
internal fun IntervalPicker(
    choices: IntervalChoices,
    days: Int?,
    nextDueEpochDay: Long?,
    today: Long,
    error: String?,
    enabled: Boolean,
    onPick: (Int) -> Unit,
) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    PresetChips(choices, days, "interval", enabled, onPick)
    ActionButton("다른 주기 고르기", "interval-other", Modifier.fillMaxWidth(), ButtonStyle.Outlined, enabled = enabled) { choosing = true }
    if (error == null) {
        // Read out: after a chip is picked nothing else says what the choice led to.
        val summary = intervalSummary(days, nextDueEpochDay, today, choices.inYears)
        IntervalSummary(summary, Modifier.announcedInPlace(summary).tagged("interval-summary"))
    } else {
        AppText(error, Modifier.tagged("interval-error").announced(), TextRole.Error)
    }
    if (choosing) IntervalSheet(choices, days, nextDueEpochDay, today, onPick) { choosing = false }
}

/** An `intervalSummary`: the interval and the day it leads to, one under the other where a line is too short for both. */
@Composable
internal fun IntervalSummary(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Unspecified) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val short = LocalDensity.current.fontScale >= Dimens.LARGE_FONT_SCALE || maxWidth <= 288.dp
        AppText(text, modifier.fillMaxWidth(), TextRole.Supporting, align = align, drawn = if (short) text.replace(" · ", "\n") else text)
    }
}

/** The usual intervals; one the user made up stands among them, so the present choice is always marked. */
@Composable
private fun PresetChips(choices: IntervalChoices, days: Int?, tag: String, enabled: Boolean, onPick: (Int) -> Unit) {
    val shown = (choices.presets + listOfNotNull(days)).distinct().sorted()
    ChoiceChips(shown.map { Choice(it, intervalName(it, choices.inYears), "$tag-$it") }, days, enabled, onPick)
}

@Composable
private fun IntervalSheet(
    choices: IntervalChoices,
    initial: Int?,
    nextDueEpochDay: Long?,
    today: Long,
    onApply: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var days by rememberSaveable { mutableStateOf(initial) }
    BottomSheet(
        "직접 주기 고르기",
        "interval-sheet",
        onDismiss,
        choices.label,
        footer = { close ->
            val picked = days
            ActionButton("이 주기 적용", "interval-apply", Modifier.fillMaxWidth(), ButtonStyle.Filled, enabled = picked != null) {
                if (picked != null) close { onApply(picked) }
            }
        },
    ) {
        PresetChips(choices, days, "interval-sheet", enabled = true) { days = it }
        Stepper(days, choices.maxDays) { days = it }
        IntervalSummary(intervalSummary(days, nextDueEpochDay, today, choices.inYears), Modifier.tagged("interval-sheet-summary"), TextAlign.Center)
    }
}

/** One day less or more in 1..[max]; holding a button goes on. From nothing picked, + starts at 1. */
@Composable
private fun Stepper(days: Int?, max: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        StepButton(Res.drawable.leafdam_ic_minus, "주기 하루 줄이기", "interval-less", enabled = days != null && days > 1) {
            if (days != null && days > 1) onChange(days - 1)
        }
        val shown = if (days == null) "미선택" else "${days}일"
        AppText(shown, Modifier.weight(1f).announcedInPlace(shown).tagged("interval-days"), TextRole.Headline, align = TextAlign.Center)
        StepButton(Res.drawable.leafdam_ic_add, "주기 하루 늘리기", "interval-more", enabled = (days ?: 0) < max) {
            if ((days ?: 0) < max) onChange((days ?: 0) + 1)
        }
    }
}

@Composable
private fun StepButton(icon: org.jetbrains.compose.resources.DrawableResource, label: String, tag: String, enabled: Boolean, onStep: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val step by rememberUpdatedState(onStep)
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(pressed && enabled) {
        held = false
        if (!pressed || !enabled) return@LaunchedEffect
        delay(HOLD_BEFORE_REPEAT_MILLIS)
        held = true
        while (true) {
            step()
            delay(REPEAT_MILLIS)
        }
    }
    IconAction(
        icon,
        label,
        tag,
        Modifier.background(colors.surface, CircleShape).border(Dimens.hairline, if (enabled) colors.outline else colors.outlineVariant, CircleShape),
        enabled,
        interaction,
    ) {
        // Letting go after a hold is a click as well; the days it passed are already counted.
        if (!held) onStep()
        held = false
    }
}
