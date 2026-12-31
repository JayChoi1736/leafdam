package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_back
import app.leafdam.resources.leafdam_ic_next
import app.leafdam.resources.leafdam_scene_empty
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource

private const val PLACEHOLDER_DELAY_MILLIS = 150L

@Composable
internal fun gutter(): Dp {
    val density = LocalDensity.current
    val width = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    return when {
        density.fontScale >= Dimens.LARGE_FONT_SCALE -> Spacing.md
        width < 400.dp -> Spacing.lg
        else -> Spacing.xl
    }
}

/**
 * One screen: the app bar with [title] (and the way back when [onBack] is set), scrolling
 * [content], the app's messages, and [bottomBar], which stays above the keyboard.
 *
 * While [loading], placeholders stand in for the content. The scroll position is kept with the
 * content, so it comes back once the data is there and not before.
 */
@Composable
internal fun ScreenScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    loading: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ScreenFrame(title, onBack, actions, bottomBar) {
        val body = Modifier.widthIn(max = Dimens.maxContentWidth).fillMaxWidth()
            .padding(start = gutter(), end = gutter(), top = Dimens.contentTop, bottom = Dimens.snackbarClearance)
        if (loading) {
            Placeholders(body)
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(body, Arrangement.spacedBy(Spacing.lg), content = content)
            }
        }
    }
}

/** What every screen has around its content: the app bar, the app's messages and [bottomBar]. */
@Composable
internal fun ScreenFrame(
    title: String,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: (@Composable () -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sides = WindowInsets.safeDrawing.only(if (bottomBar == null) WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom else WindowInsetsSides.Horizontal)
    Column(Modifier.fillMaxSize().background(colors.background)) {
        AppBar(title, onBack, actions)
        Box(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(sides), contentAlignment = Alignment.TopCenter) {
            content()
            SnackbarHost(LocalSnackbars.current, Modifier.align(Alignment.BottomCenter))
        }
        if (bottomBar != null) {
            Column(Modifier.fillMaxWidth().background(colors.surface)) {
                Hairline()
                Box(
                    Modifier.fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    contentAlignment = Alignment.Center,
                ) { bottomBar() }
            }
        }
    }
}

@Composable
private fun AppBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit) {
    // The arrow is drawn 16dp inside its button; it starts on the same line as the content below.
    val arrowStart = gutter() - Spacing.lg
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Row(
            Modifier.fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .defaultMinSize(minHeight = Dimens.appBar)
                .padding(start = if (onBack == null) gutter() else arrowStart.coerceAtLeast(0.dp), end = Spacing.xs),
            Arrangement.spacedBy(Spacing.xs),
            Alignment.CenterVertically,
        ) {
            if (onBack != null) IconAction(Res.drawable.leafdam_ic_back, "뒤로", "back", shift = arrowStart.coerceAtMost(0.dp), onClick = onBack)
            AppText(title, Modifier.weight(1f).padding(vertical = Spacing.sm), TextRole.Bar)
            actions()
        }
        Hairline()
    }
}

@Composable
internal fun MainActionBar(content: @Composable (Modifier) -> Unit) {
    Box(Modifier.widthIn(max = Dimens.maxContentWidth).fillMaxWidth().padding(horizontal = gutter(), vertical = Spacing.sm)) {
        content(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(Dimens.hairline).background(MaterialTheme.colorScheme.outlineVariant))
}

/**
 * The largest text of a screen: what it is about, the account [email] if it is about one, and one
 * quiet line under it. [wholeEmail] when the user must be able to tell the account for certain: a
 * long address then goes on over more lines. [news]: it changes while the page is open and is read out.
 */
@Composable
internal fun Lead(
    title: String,
    supporting: String? = null,
    titleTag: String = "",
    supportingTag: String = "",
    email: String? = null,
    wholeEmail: Boolean = false,
    news: Boolean = false,
) {
    Column(Modifier.fillMaxWidth().padding(bottom = Spacing.xs), Arrangement.spacedBy(Spacing.xs)) {
        AppText(title, (if (news) Modifier.announcedInPlace(title) else Modifier).tagged(titleTag), TextRole.Headline)
        if (email != null) {
            val emailTag = Modifier.tagged("$supportingTag-email")
            if (wholeEmail) AppText(email, emailTag, TextRole.Strong) else EmailText(email, emailTag, TextRole.Strong)
        }
        if (supporting != null) AppText(supporting, Modifier.tagged(supportingTag), TextRole.Supporting)
    }
}

@Composable
internal fun SectionHead(title: String, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
        AppText(title, Modifier.weight(1f), TextRole.Section)
        action?.invoke()
    }
}

@Composable
private fun CardColors(content: Color, supporting: Color, body: @Composable () -> Unit) {
    CompositionLocalProvider(LocalContentColor provides content, LocalSupportingColor provides supporting, content = body)
}

/**
 * The basic block of every screen. With [onClick] the whole card is one button that a screen reader
 * announces with [clickLabel]; its texts are then read as one.
 */
@Composable
internal fun AppCard(
    modifier: Modifier = Modifier,
    tag: String = "",
    onClick: (() -> Unit)? = null,
    clickLabel: String? = null,
    padding: PaddingValues = PaddingValues(Spacing.lg),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    CardColors(colors.onSurface, colors.onSurfaceVariant) {
        Column(
            modifier.fillMaxWidth().block(MaterialTheme.shapes.large, colors.surface, colors.outlineVariant, onClick, clickLabel)
                .tagged(tag).padding(padding),
            Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun HeroCard(modifier: Modifier = Modifier, tag: String = "", content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    CardColors(colors.onPrimaryContainer, colors.onPrimaryContainer) {
        Column(
            modifier.fillMaxWidth().block(MaterialTheme.shapes.extraLarge, colors.primaryContainer).tagged(tag).padding(Spacing.xl),
            Arrangement.spacedBy(Spacing.sm),
            content = content,
        )
    }
}

@Composable
private fun Modifier.block(
    shape: Shape,
    color: Color,
    border: Color? = null,
    onClick: (() -> Unit)? = null,
    clickLabel: String? = null,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    return clip(shape).background(color)
        .then(if (border != null) Modifier.border(Dimens.hairline, border, shape) else Modifier)
        .then(
            if (onClick != null) {
                Modifier.focusRing(interaction, shape).clickable(interaction, ripple(), onClickLabel = clickLabel, role = Role.Button, onClick = onClick)
            } else {
                Modifier
            },
        )
}

/**
 * Something the user should know, with at most one way to act on it. [title] says it in a few words
 * when [text] goes on. [problem] is for what went wrong, [quiet] for what is good to know and asks
 * for nothing; [news] came while the page was open, so a screen reader reads it out. [email] is the
 * account it is about.
 */
@Composable
internal fun Notice(
    text: String,
    icon: DrawableResource,
    modifier: Modifier = Modifier,
    textTag: String = "",
    title: String? = null,
    problem: Boolean = false,
    quiet: Boolean = false,
    news: Boolean = false,
    email: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val (paper, content) = when {
        problem -> colors.errorContainer to colors.error
        quiet -> colors.surface to colors.onSurfaceVariant
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    CardColors(content, content) {
        Row(
            modifier.fillMaxWidth().block(MaterialTheme.shapes.large, paper, if (quiet) colors.outlineVariant else null)
                .padding(Spacing.lg),
            Arrangement.spacedBy(10.dp),
        ) {
            AppIcon(icon, tint = content)
            Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.sm)) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    if (title != null) AppText(title, role = TextRole.Strong, color = if (quiet) colors.onSurface else content)
                    if (email != null) EmailText(email, Modifier.tagged("$textTag-email"), TextRole.Strong)
                    AppText(text, (if (news) Modifier.announced() else Modifier).tagged(textTag))
                }
                action?.invoke()
            }
        }
    }
}

/** A [Notice] in one line, for what can wait below the page's own content. The whole row leads to where it is settled. */
@Composable
internal fun NoticeRow(text: String, icon: DrawableResource, tag: String, clickLabel: String, textTag: String = "", onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().block(MaterialTheme.shapes.large, colors.surface, colors.outlineVariant, onClick, clickLabel)
            .tagged(tag).defaultMinSize(minHeight = Dimens.touchTarget).padding(horizontal = Spacing.lg, vertical = Spacing.md),
        Arrangement.spacedBy(Spacing.sm),
        Alignment.CenterVertically,
    ) {
        AppIcon(icon, tint = colors.onPrimaryContainer)
        AppText(text, Modifier.weight(1f).tagged(textTag), color = colors.onSurface)
        AppIcon(Res.drawable.leafdam_ic_next, tint = colors.onSurfaceVariant)
    }
}

/** What the user can do about a [Notice], as words in line with its text; the filled button stays the page's own. */
@Composable
internal fun NoticeAction(text: String, tag: String, busy: Boolean = false, onClick: () -> Unit) =
    ActionButton(text, tag, Modifier.offset(x = -ButtonInset), busy = busy, onClick = onClick)

/** A short state in a pill. [problem] is for what is late or failed, [quiet] for nothing there; the words say so as well. */
@Composable
internal fun Badge(text: String, modifier: Modifier = Modifier, tag: String = "", problem: Boolean = false, quiet: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val (paper, ink) = when {
        problem -> colors.errorContainer to colors.error
        quiet -> colors.surfaceContainerHighest to colors.onSurfaceVariant
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    Box(modifier.clip(Corners.pill).background(paper).tagged(tag).padding(horizontal = 10.dp, vertical = 3.dp)) {
        AppText(text, role = TextRole.Caption, color = ink)
    }
}

@Composable
internal fun MenuRow(
    icon: DrawableResource,
    title: String,
    tag: String,
    supporting: String? = null,
    supportingTag: String = "",
    enabled: Boolean = true,
    email: String? = null,
    trailing: @Composable () -> Unit = { AppIcon(Res.drawable.leafdam_ic_next, tint = LocalSupportingColor.current) },
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val picture = @Composable {
        Box(Modifier.size(40.dp).clip(MaterialTheme.shapes.small).background(colors.primaryContainer), Alignment.Center) {
            AppIcon(icon, tint = colors.onPrimaryContainer)
        }
    }
    MenuRow(picture, title, tag, supporting, supportingTag, enabled, email, trailing, onClick)
}

/** With a [picture] of what the row is about in place of an icon, as in a list of plants. [email]: the account it is about. */
@Composable
internal fun MenuRow(
    picture: @Composable () -> Unit,
    title: String,
    tag: String,
    supporting: String? = null,
    supportingTag: String = "",
    enabled: Boolean = true,
    email: String? = null,
    trailing: @Composable () -> Unit = { AppIcon(Res.drawable.leafdam_ic_next, tint = LocalSupportingColor.current) },
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 58.dp).clip(MaterialTheme.shapes.small)
            .focusRing(interaction, MaterialTheme.shapes.small)
            .clickable(interaction, ripple(), enabled = enabled, role = Role.Button, onClick = onClick)
            .tagged(tag).padding(vertical = Spacing.sm),
        Arrangement.spacedBy(Spacing.md),
        Alignment.CenterVertically,
    ) {
        picture()
        Column(Modifier.weight(1f)) {
            AppText(title, role = TextRole.Strong)
            if (email != null) EmailText(email, Modifier.tagged("$supportingTag-email"), TextRole.Supporting)
            if (supporting != null) AppText(supporting, Modifier.tagged(supportingTag), TextRole.Supporting)
        }
        trailing()
    }
}

/**
 * [news]: the page answers what the user just did, so a screen reader reads it out. [email] is the
 * account it is about. [details] is for what a sentence would make hard to compare.
 */
@Composable
internal fun EmptyState(
    title: String,
    supporting: String?,
    tag: String,
    drawing: DrawableResource = Res.drawable.leafdam_scene_empty,
    supportingTag: String = "",
    news: Boolean = false,
    email: String? = null,
    details: (@Composable () -> Unit)? = null,
    action: (@Composable (Modifier) -> Unit)? = null,
) {
    val spoken = if (news) Modifier.announced() else Modifier
    AppCard(padding = PaddingValues(Spacing.xl)) {
        Artwork(drawing, Modifier.fillMaxWidth().height(180.dp))
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            AppText(title, spoken.tagged(tag), TextRole.Section, align = TextAlign.Center)
            if (email != null) EmailText(email, spoken.tagged("$supportingTag-email"), TextRole.Strong)
            if (supporting != null) AppText(supporting, spoken.tagged(supportingTag), TextRole.Supporting, align = TextAlign.Center)
        }
        details?.invoke()
        action?.invoke(Modifier.fillMaxWidth())
    }
}

/** Stands in for content that takes longer than a blink to load; [content] has the shape of what is coming. */
@Composable
internal fun Placeholders(modifier: Modifier, content: @Composable ColumnScope.() -> Unit = { repeat(2) { PlaceholderCard() } }) {
    val visible by produceState(false) {
        delay(PLACEHOLDER_DELAY_MILLIS)
        value = true
    }
    if (!visible) return
    Column(modifier.tagged("loading").semantics { contentDescription = "불러오는 중" }, Arrangement.spacedBy(Spacing.lg), content = content)
}

@Composable
private fun PlaceholderCard() {
    AppCard {
        PlaceholderBar(0.6f, 30.dp)
        PlaceholderBar(1f, 120.dp)
        PlaceholderBar(1f, 15.dp)
        PlaceholderBar(0.68f, 15.dp)
    }
}

@Composable
internal fun PlaceholderBar(fraction: Float, height: Dp, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(fraction).height(height).clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.surfaceContainerHighest))
}
