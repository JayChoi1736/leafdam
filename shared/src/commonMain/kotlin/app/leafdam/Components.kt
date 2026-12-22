package app.leafdam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.SyncState
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.keepWords
import app.leafdam.ui.syncLabel
import kotlin.coroutines.cancellation.CancellationException

internal enum class TextRole { Body, Strong, Supporting, Error }

internal enum class ButtonStyle { Filled, Outlined, Text, Destructive }

internal class Action(
    val text: String,
    val tag: String,
    val style: ButtonStyle = ButtonStyle.Text,
    val enabled: Boolean = true,
    val description: String? = null,
    val onClick: () -> Unit,
)

/**
 * Space a child of [ScreenColumn] keeps from the one before or after it instead of [Spacing.sm].
 * Between two children the larger wish holds.
 */
private class Gap(val before: Dp = Spacing.sm, val after: Dp = Spacing.sm) : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): Any = this@Gap
}

private val AfterTitle = Gap(after = Spacing.md)
private val BeforeSection = Gap(before = Spacing.section)

@Composable
internal fun ScreenColumn(content: @Composable () -> Unit) {
    Layout(
        content,
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = Spacing.gutter, end = Spacing.gutter, top = Spacing.lg, bottom = Spacing.section),
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val gaps = measurables.map { it.parentData as? Gap }
        var height = 0
        val tops = placeables.mapIndexed { index, placeable ->
            if (index > 0) {
                height += maxOf(gaps[index - 1]?.after ?: Spacing.sm, gaps[index]?.before ?: Spacing.sm).roundToPx()
            }
            height.also { height += placeable.height }
        }
        layout(constraints.constrainWidth(placeables.maxOfOrNull { it.width } ?: 0), constraints.constrainHeight(height)) {
            placeables.forEachIndexed { index, placeable -> placeable.placeRelative(0, tops[index]) }
        }
    }
}

/** Screen readers and tests still get [text] itself, because the outer semantics win over BasicText's own. */
@Composable
private fun Words(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    BasicText(remember(text) { keepWords(text) }, modifier.semantics { this.text = AnnotatedString(text) }, style = style)
}

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier) {
    Words(
        text,
        MaterialTheme.typography.headlineMedium.copy(color = MaterialTheme.colorScheme.onSurface),
        modifier.then(AfterTitle).semantics { heading() },
    )
}

@Composable
internal fun Brand(heading: Boolean = false) {
    if (heading) {
        Title(APP_NAME)
    } else {
        Words(APP_NAME, MaterialTheme.typography.headlineMedium.copy(color = MaterialTheme.colorScheme.primary))
    }
}

@Composable
internal fun AppText(text: String, modifier: Modifier = Modifier, role: TextRole = TextRole.Body) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val style = when (role) {
        TextRole.Body -> type.bodyLarge.copy(color = colors.onSurface)
        TextRole.Strong -> type.bodyLarge.copy(color = colors.onSurface, fontWeight = FontWeight.Bold)
        TextRole.Supporting -> type.bodyMedium.copy(color = colors.onSurfaceVariant)
        TextRole.Error -> type.bodyMedium.copy(color = colors.error)
    }
    Words(text, style, modifier)
}

@Composable
internal fun Divider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(Dimens.hairline).background(MaterialTheme.colorScheme.outlineVariant))
}

@Composable
internal fun Section(text: String, detail: String? = null) {
    Column(Modifier.fillMaxWidth().then(BeforeSection).semantics(mergeDescendants = true) { heading() }) {
        Divider()
        Spacer(Modifier.height(Spacing.md))
        Words(text, MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface))
        detail?.let { AppText(it, Modifier.padding(top = Spacing.xs), TextRole.Supporting) }
    }
}

@Composable
internal fun ListRow(
    tag: String,
    onClick: () -> Unit,
    clickLabel: String = "상세 보기",
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = Dimens.touchTarget)
            .then(if (pressed) Modifier.background(colors.primaryContainer) else Modifier)
            .then(if (focused) Modifier.border(Dimens.emphasis, colors.primary) else Modifier)
            .drawBehind {
                val y = size.height - Dimens.hairline.toPx() / 2
                drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y), Dimens.hairline.toPx())
            }
            .clickable(interaction, indication = null, role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
            .padding(vertical = Spacing.md).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs), content = content)
        Spacer(Modifier.width(Spacing.xs))
        Chevron(colors.outline, back = false)
    }
}

/** Drawn only: the label next to it is what accessibility services read. */
@Composable
private fun Chevron(color: Color, back: Boolean) {
    Canvas(Modifier.size(Dimens.icon)) {
        val unit = size.width / 24f
        val (open, point) = if (back) 15 * unit to 9 * unit else 9 * unit to 15 * unit
        val path = Path().apply {
            moveTo(open, 6 * unit)
            lineTo(point, 12 * unit)
            lineTo(open, 18 * unit)
        }
        drawPath(path, color, style = Stroke(Dimens.iconStroke.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private class ButtonLook(val container: Color?, val content: Color, val border: Color?)

private fun buttonLook(style: ButtonStyle, enabled: Boolean, pressed: Boolean, selected: Boolean, colors: ColorScheme): ButtonLook {
    val danger = style == ButtonStyle.Destructive
    return when {
        !enabled -> ButtonLook(colors.surfaceContainerLow, colors.onSurfaceVariant, null)
        pressed && danger -> ButtonLook(colors.surfaceContainerLow, colors.error, colors.error)
        pressed -> ButtonLook(colors.primaryContainer, colors.primary, if (style == ButtonStyle.Filled) colors.primary else null)
        selected -> ButtonLook(colors.primaryContainer, colors.primary, colors.primary)
        else -> when (style) {
            ButtonStyle.Filled -> ButtonLook(colors.primary, colors.onPrimary, null)
            ButtonStyle.Outlined -> ButtonLook(null, colors.primary, colors.outline)
            ButtonStyle.Text -> ButtonLook(null, colors.primary, null)
            ButtonStyle.Destructive -> ButtonLook(null, colors.error, colors.error)
        }
    }
}

@Composable
internal fun ActionButton(
    text: String,
    tag: String,
    enabled: Boolean = true,
    style: ButtonStyle = ButtonStyle.Text,
    modifier: Modifier = Modifier,
    description: String? = null,
    selected: Boolean? = null,
    centered: Boolean = style == ButtonStyle.Filled,
    divider: Boolean = false,
    back: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val look = buttonLook(style, enabled, pressed, selected == true, colors)
    val filled = look.container == colors.primary
    Box(
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = Dimens.touchTarget)
            .then(if (look.container != null) Modifier.background(look.container, shape) else Modifier)
            .then(if (look.border != null) Modifier.border(Dimens.hairline, look.border, shape) else Modifier)
            .drawWithContent {
                drawContent()
                if (divider) {
                    val y = size.height - Dimens.hairline.toPx() / 2
                    drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y), Dimens.hairline.toPx())
                }
                if (focused) {
                    val inset = if (filled) Spacing.xs.toPx() else Dimens.emphasis.toPx() / 2
                    val radius = (shape.topStart.toPx(size, this) - inset).coerceAtLeast(0f)
                    drawRoundRect(
                        if (filled) colors.onPrimary else colors.primary,
                        Offset(inset, inset),
                        Size(size.width - 2 * inset, size.height - 2 * inset),
                        CornerRadius(radius),
                        Stroke(Dimens.emphasis.toPx()),
                    )
                }
            }
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                if (description != null) contentDescription = description
                if (selected != null) this.selected = selected
            }
            .padding(Spacing.md).testTag(tag),
        contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (back) {
                Chevron(look.content, back = true)
                Spacer(Modifier.width(Spacing.xs))
            }
            Words(
                text,
                MaterialTheme.typography.labelLarge.copy(
                    color = look.content,
                    textAlign = if (centered) TextAlign.Center else TextAlign.Start,
                ),
            )
        }
    }
}

/** Leaves the screen the way the system back button does. */
@Composable
internal fun BackButton(text: String, navigator: Navigator, tag: String = "back", style: ButtonStyle = ButtonStyle.Text) {
    ActionButton(text, tag, style = style, back = true) { navigator.back() }
}

@Composable
internal fun ActionRow(actions: List<Action>) {
    val largeText = LocalDensity.current.fontScale >= Dimens.stackFontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (largeText || maxWidth < Dimens.stackWidth) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                actions.forEach { ActionButton(it.text, it.tag, it.enabled, it.style, description = it.description, onClick = it.onClick) }
            }
        } else {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                actions.forEach {
                    ActionButton(
                        it.text, it.tag, it.enabled, it.style, Modifier.weight(1f).fillMaxHeight(), it.description,
                        centered = true, onClick = it.onClick,
                    )
                }
            }
        }
    }
}

@Composable
internal fun InlineConfirmation(
    question: String,
    questionTag: String,
    confirm: Action,
    dismiss: Action,
    error: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(top = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        AppText(question, Modifier.testTag(questionTag))
        error?.invoke()
        for (action in listOf(confirm, dismiss)) {
            ActionButton(action.text, action.tag, action.enabled, action.style, description = action.description, onClick = action.onClick)
        }
    }
}

@Composable
internal fun LabeledField(
    label: String,
    value: String,
    tag: String,
    error: String?,
    keyboardType: KeyboardType = KeyboardType.Text,
    singleLine: Boolean = true,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val (borderWidth, borderColor) = when {
        error != null -> Dimens.emphasis to colors.error
        focused -> Dimens.emphasis to colors.primary
        else -> Dimens.hairline to colors.outline
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Words(label, MaterialTheme.typography.labelLarge.copy(color = colors.onSurface))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth()
                .semantics {
                    contentDescription = label
                    if (error != null) error(error)
                }
                .testTag(tag),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            singleLine = singleLine,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboardType),
            // Masked on screen and marked as a password for accessibility services.
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            interactionSource = interaction,
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { input ->
                Box(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = Dimens.touchTarget)
                        .background(colors.surface, shape)
                        .border(borderWidth, borderColor, shape)
                        .padding(Spacing.md),
                    contentAlignment = Alignment.CenterStart,
                ) { input() }
            },
        )
        error?.let { AppText(it, Modifier.testTag("$tag-error"), TextRole.Error) }
    }
}

@Composable
internal fun ComparedValue(text: String, tag: String) {
    AppText(
        text,
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.medium)
            .padding(Spacing.md).testTag(tag),
    )
}

@Composable
internal fun StatusLine(text: String, tag: String, failed: Boolean) {
    AppText(text, Modifier.testTag(tag), if (failed) TextRole.Error else TextRole.Supporting)
}

/** Where a record stands on its way to the server; nothing when it is there or has no account. */
@Composable
internal fun SyncLine(state: SyncState?, tag: String) {
    if (state == null) return
    StatusLine(syncLabel(state), tag, failed = state == SyncState.FAILED || state == SyncState.REJECTED)
}

private class LoadedPhoto(val bitmap: ImageBitmap?)

/**
 * Photo [photoId], or [missingMessage] while its file cannot be opened; the record stays either
 * way. Read again when [reloadKey] changes, e.g. after the file came from the server.
 */
@Composable
internal fun PhotoView(
    photos: GrowthPhotos,
    photoId: String,
    description: String,
    tag: String,
    reloadKey: Int = 0,
    missingMessage: String = MESSAGE_PHOTO_MISSING,
    missingRole: TextRole = TextRole.Error,
) {
    val loaded = produceState<LoadedPhoto?>(null, photoId, reloadKey) {
        value = try {
            LoadedPhoto(photos.load(photoId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadedPhoto(null)
        }
    }.value ?: return
    val bitmap = loaded.bitmap
    if (bitmap == null) {
        AppText(missingMessage, Modifier.testTag("$tag-missing"), missingRole)
    } else {
        Image(
            bitmap,
            description,
            Modifier.size(Dimens.photo).clip(MaterialTheme.shapes.large).testTag(tag),
            contentScale = ContentScale.Crop,
        )
    }
}
