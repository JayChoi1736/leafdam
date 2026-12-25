package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActionScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_close
import app.leafdam.resources.leafdam_ic_eye
import app.leafdam.resources.leafdam_ic_eye_off
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile


/**
 * A text field under its [label]. [error] is shown below it and read with it. The keyboard's action
 * key runs [onImeAction]; without one, "next" moves to the field below and "done" closes the keyboard.
 *
 * A one-line field has a button that empties it, a [password] one that shows what was typed.
 * [autofill] tells password managers what belongs here. [counter] says how full the field is. After
 * a rotation or a change of theme the field in use has the cursor again.
 */
@Composable
internal fun LabeledField(
    label: String,
    value: String,
    tag: String,
    error: String?,
    placeholder: String = "",
    helper: String? = null,
    counter: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onImeAction: (() -> Unit)? = null,
    singleLine: Boolean = true,
    password: Boolean = false,
    autofill: ContentType? = null,
    enabled: Boolean = true,
    focus: FocusRequester = remember { FocusRequester() },
    onValueChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var inUse by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (inUse) focus.requestFocus() }
    LaunchedEffect(focused) { inUse = focused }
    var shown by remember { mutableStateOf(false) }
    // The cursor starts at the end of what is already there. The caller's text wins over what was typed last.
    var typed by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val current = if (typed.text == value) typed else TextFieldValue(value, TextRange(value.length))
    SideEffect { typed = current }
    var edits by remember { mutableIntStateOf(0) }
    fun edit(next: TextFieldValue) {
        val changed = next.text != typed.text
        if (changed || next.selection != typed.selection) edits++
        typed = next
        if (changed) onValueChange(next.text)
    }
    // The page follows the cursor while the user types or moves it and while the keyboard opens under it.
    // Not when the window comes back from a sheet or the photo picker, nor when the screen changes the text
    // itself, as after a refused password: what was chosen or answered is what to look at then.
    val text = remember { BringIntoViewRequester() }
    val count = remember { BringIntoViewRequester() }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime
    val window = LocalWindowInfo.current

    var followed by remember { mutableIntStateOf(0) }
    LaunchedEffect(focused, edits) {
        if (!focused) return@LaunchedEffect
        val edited = edits != followed
        followed = edits
        if (!edited && error != null) return@LaunchedEffect // the error below is what to look at then
        var highest = -1
        snapshotFlow { if (window.isWindowFocused) keyboard.getBottom(density) else null }.takeWhile { it != null }.collectLatest { height ->
            if (height == null || height <= highest) return@collectLatest
            highest = height
            withFrameNanos {} // until it is laid out
            val shown = layout ?: return@collectLatest
            val cursor = typed.selection.end.coerceAtMost(shown.layoutInput.text.length)
            text.bringIntoView(shown.getCursorRect(cursor).inflate(with(density) { Spacing.md.toPx() }))
            // On the last line the count comes along. It asks for itself: the field cuts off what reaches out of it.
            if (shown.getLineForOffset(cursor) == shown.lineCount - 1) count.bringIntoView()
        }
    }
    val (borderWidth, borderColor) = when {
        error != null -> Dimens.emphasis to colors.error
        focused -> Dimens.emphasis to colors.primary
        else -> Dimens.hairline to colors.outline
    }
    val plainText = keyboardType == KeyboardType.Text && !password
    val action: (KeyboardActionScope.() -> Unit)? = onImeAction?.let { run -> { run() } }
    Column(Modifier.fillMaxWidth().scrolledTo(error.takeIf { focused }, followKeyboard = true, toLowerEdge = true), Arrangement.spacedBy(6.dp)) {
        AppText(label, role = TextRole.Strong)
        BasicTextField(
            value = current,
            onValueChange = ::edit,
            modifier = Modifier.fillMaxWidth()
                .focusRequester(focus)
                .semantics {
                    contentDescription = label
                    if (error != null) error(error)
                    if (autofill != null) contentType = autofill
                }
                .testTag(tag),
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = if (enabled) colors.onSurface else colors.onSurfaceVariant),
            singleLine = singleLine,
            minLines = if (singleLine) 1 else 4,
            keyboardOptions = KeyboardOptions(
                capitalization = if (plainText) KeyboardCapitalization.Sentences else KeyboardCapitalization.None,
                autoCorrectEnabled = plainText,
                keyboardType = if (password) KeyboardType.Password else keyboardType,
                imeAction = if (singleLine) imeAction else ImeAction.Default,
            ),
            keyboardActions = KeyboardActions(onDone = action, onNext = action, onGo = action),
            visualTransformation = if (password && !shown) PasswordVisualTransformation() else VisualTransformation.None,
            onTextLayout = { layout = it },
            interactionSource = interaction,
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { input ->
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp)
                        .background(colors.surface, shape).border(borderWidth, borderColor, shape)
                        .padding(start = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).padding(vertical = Spacing.md).bringIntoViewRequester(text)) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) AppText(placeholder, color = colors.onSurfaceVariant)
                        input()
                    }
                    when {
                        password -> IconAction(
                            if (shown) Res.drawable.leafdam_ic_eye_off else Res.drawable.leafdam_ic_eye,
                            if (shown) "비밀번호 숨기기" else "비밀번호 보기",
                            "$tag-show",
                            enabled = enabled,
                        ) { shown = !shown }
                        singleLine && value.isNotEmpty() && enabled -> IconAction(Res.drawable.leafdam_ic_close, "$label 지우기", "$tag-clear") {
                            edit(TextFieldValue())
                            focus.requestFocus()
                        }
                        else -> Box(Modifier.padding(end = Spacing.md))
                    }
                }
            },
        )
        if (counter != null) AppText(counter, Modifier.fillMaxWidth().bringIntoViewRequester(count).testTag("$tag-count"), TextRole.Supporting, align = TextAlign.End)
        if (error != null) {
            AppText(error, Modifier.testTag("$tag-error").announced(), TextRole.Error)
        } else if (helper != null) {
            AppText(helper, role = TextRole.Supporting)
        }
    }
}

/**
 * Scrolls to what carries it when [news] appears or changes: an answer must not wait above the
 * screen, nor an error behind the keyboard. With [followKeyboard] it does so again each time the
 * keyboard moves; only for the field in use, or it would pull the page away from that field.
 * [toLowerEdge] is for what may be taller than the screen and has the news at its end.
 */
@Composable
internal fun Modifier.scrolledTo(news: Any?, followKeyboard: Boolean = false, toLowerEdge: Boolean = false): Modifier {
    val view = remember { BringIntoViewRequester() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val keyboard = WindowInsets.ime
    val density = LocalDensity.current
    LaunchedEffect(news) {
        if (news == null) return@LaunchedEffect
        val heights = snapshotFlow { keyboard.getBottom(density) }
        (if (followKeyboard) heights else heights.take(1)).collectLatest {
            withFrameNanos {} // until it is laid out
            view.bringIntoView(
                if (toLowerEdge) {
                    with(density) { Rect(0f, (size.height - 120.dp.toPx()).coerceAtLeast(0f), size.width.toFloat(), size.height + Spacing.lg.toPx()) }
                } else {
                    null
                },
            )
        }
    }
    return onSizeChanged { size = it }.bringIntoViewRequester(view)
}

/** Puts the cursor into the screen's first field when the screen opens, once; not again after a rotation. */
@Composable
internal fun FocusOnOpen(focus: FocusRequester) {
    var done by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!done) focus.requestFocus()
        done = true
    }
}
