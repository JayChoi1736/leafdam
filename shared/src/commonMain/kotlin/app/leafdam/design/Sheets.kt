package app.leafdam.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_close
import kotlinx.coroutines.launch

internal typealias CloseSheet = (change: () -> Unit) -> Unit

/** How many sheets stand on the one around this content; null outside of every sheet. */
private val LocalSheetsAbove = compositionLocalOf<MutableIntState?> { null }

/**
 * A panel from the bottom edge. 닫기, back, a tap outside and a swipe down close it without changing
 * anything. A form in it says when it has [changed]: they all ask first then, and do nothing while
 * it is [busy] saving. [content] scrolls when it is taller than the screen; [footer] stays in view.
 * A sheet opened from this one stands in front: only that one has a handle and dims what is behind.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BottomSheet(
    title: String,
    tag: String,
    onDismiss: () -> Unit,
    supporting: String? = null,
    gutter: Dp = Spacing.xl,
    changed: Boolean = false,
    busy: Boolean = false,
    footer: (@Composable (CloseSheet) -> Unit)? = null,
    content: @Composable ColumnScope.(CloseSheet) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    var asking by rememberSaveable { mutableStateOf(false) }
    val guarded = changed || busy
    val mayLeave by rememberUpdatedState {
        if (guarded && !closing && !busy) asking = true
        closing || !guarded
    }
    val state = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember { { it != SheetValue.Hidden || mayLeave() } },
    )
    val close: CloseSheet = { change ->
        if (!closing) {
            closing = true
            change()
            scope.launch { state.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
    val below = LocalSheetsAbove.current
    DisposableEffect(below) {
        below?.let { it.intValue++ }
        onDispose { below?.let { it.intValue-- } }
    }
    val above = remember { mutableIntStateOf(0) }
    val inFront = above.intValue == 0
    val scrim by animateColorAsState(if (inFront) colors.scrim.copy(alpha = 0.5f) else Color.Transparent, tween(Motion.SHEET))
    // Material's own tap outside is a second "close" for screen readers, which already have 닫기.
    val outside = Modifier.fillMaxSize()
        .pointerInput(Unit) { detectTapGestures { if (it.y < state.requireOffset() && mayLeave()) close {} } }
        .wrapContentSize(Alignment.TopCenter)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = outside,
        sheetState = state,
        shape = Corners.sheet,
        containerColor = colors.surface,
        contentColor = colors.onSurface,
        tonalElevation = 0.dp,
        scrimColor = scrim,
        dragHandle = null,
        // Material shrinks a sheet along with the back gesture and leaves it so when it may not close.
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !guarded, shouldDismissOnClickOutside = false),
    ) {
        BackHandler(enabled = guarded) { mayLeave() }
        CompositionLocalProvider(LocalSupportingColor provides colors.onSurfaceVariant, LocalSheetsAbove provides above) {
            Column(Modifier.fillMaxWidth().tagged(tag)) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = Spacing.md, bottom = Spacing.sm).size(36.dp, 4.dp)
                        .clip(Corners.pill).background(if (inFront) colors.outline else Color.Transparent),
                )
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = Spacing.sm),
                    Arrangement.spacedBy(Spacing.md),
                ) {
                    Row(Modifier.padding(start = Spacing.xl - gutter), Arrangement.spacedBy(Spacing.sm)) {
                        Column(Modifier.weight(1f).padding(vertical = 10.dp), Arrangement.spacedBy(Spacing.xs)) {
                            AppText(title, role = TextRole.Section)
                            if (supporting != null) AppText(supporting, role = TextRole.Supporting)
                        }
                        IconAction(Res.drawable.leafdam_ic_close, "닫기", "sheet-close", enabled = !busy) { if (mayLeave()) close {} }
                    }
                    content(close)
                }
                if (footer != null) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = Spacing.xl).padding(top = Spacing.sm, bottom = Spacing.lg)) { footer(close) }
                }
            }
        }
        if (asking) {
            LeaveQuestion(
                onDiscard = {
                    asking = false
                    close {}
                },
                onStay = { asking = false },
            )
        }
    }
}

internal class DialogAction(val text: String, val tag: String, val run: () -> Unit)

/**
 * A question before something that cannot be taken back lightly. [title] names what it is about,
 * [text] says what is lost and what stays. Back and a tap outside answer like [dismiss]; while
 * [busy] nothing does. [other] is a second way to go on, below the first. [problem] is why the last
 * try did not work. [email] is the account it is about.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirm: DialogAction,
    dismiss: DialogAction,
    titleTag: String = "",
    textTag: String = "",
    destructive: Boolean = true,
    busy: Boolean = false,
    problem: String? = null,
    problemTag: String = "",
    other: DialogAction? = null,
    otherBusy: Boolean = false,
    email: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val locked = busy || otherBusy
    BasicAlertDialog(
        onDismissRequest = dismiss.run,
        properties = DialogProperties(dismissOnBackPress = !locked, dismissOnClickOutside = !locked),
    ) {
        CompositionLocalProvider(LocalSupportingColor provides colors.onSurfaceVariant) {
            Column(
                Modifier.fillMaxWidth().clip(Corners.frame).background(colors.surface).verticalScroll(rememberScrollState()).padding(Spacing.xl),
                Arrangement.spacedBy(10.dp),
                Alignment.CenterHorizontally,
            ) {
                AppText(title, Modifier.fillMaxWidth().tagged(titleTag), TextRole.Section, colors.onSurface)
                if (email != null) EmailText(email, Modifier.fillMaxWidth(), TextRole.Strong, colors.onSurface)
                AppText(text, Modifier.fillMaxWidth().padding(bottom = Spacing.sm).tagged(textTag), color = colors.onSurfaceVariant)
                if (problem != null) AppText(problem, Modifier.fillMaxWidth().announced().tagged(problemTag), TextRole.Error)
                ActionButton(
                    confirm.text,
                    confirm.tag,
                    Modifier.fillMaxWidth(),
                    if (destructive) ButtonStyle.Destructive else ButtonStyle.Filled,
                    enabled = !otherBusy,
                    busy = busy,
                    onClick = confirm.run,
                )
                if (other != null) {
                    ActionButton(other.text, other.tag, Modifier.fillMaxWidth(), ButtonStyle.Outlined, enabled = !busy, busy = otherBusy, onClick = other.run)
                }
                ActionButton(dismiss.text, dismiss.tag, Modifier.fillMaxWidth(), enabled = !locked, onClick = dismiss.run)
            }
        }
    }
}
