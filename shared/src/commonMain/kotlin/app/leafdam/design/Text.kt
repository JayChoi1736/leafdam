package app.leafdam.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import app.leafdam.ui.keepWords
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

internal enum class TextRole { Number, Headline, Section, Bar, Title, Body, Strong, Supporting, Error, Caption }

/**
 * All text of the app. Lines break at word ends (`keepWords`), while screen readers and tests get
 * [text] itself, because the outer semantics win over BasicText's own; so they do when [drawn] says
 * the same with other line breaks, or when [maxLines] cuts it.
 */
@Composable
internal fun AppText(
    text: String,
    modifier: Modifier = Modifier,
    role: TextRole = TextRole.Body,
    color: Color = Color.Unspecified,
    align: TextAlign = TextAlign.Unspecified,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    struck: Boolean = false,
    drawn: String = text,
) {
    val type = MaterialTheme.typography
    val style = when (role) {
        TextRole.Number -> type.displayMedium
        TextRole.Headline -> type.headlineMedium
        TextRole.Section -> type.headlineSmall
        TextRole.Bar -> type.titleLarge
        TextRole.Title -> type.titleMedium
        TextRole.Body -> type.bodyLarge
        TextRole.Strong -> type.bodyLarge.copy(fontWeight = FontWeight.Bold)
        TextRole.Supporting, TextRole.Error -> type.bodyMedium
        TextRole.Caption -> type.labelSmall
    }
    val ownColor = when (role) {
        TextRole.Supporting -> LocalSupportingColor.current
        TextRole.Error -> MaterialTheme.colorScheme.error
        else -> LocalContentColor.current
    }
    val isHeading = role == TextRole.Headline || role == TextRole.Section || role == TextRole.Bar
    BasicText(
        remember(drawn) { keepWords(drawn) },
        modifier.semantics {
            this.text = AnnotatedString(text)
            if (isHeading) heading()
        },
        style = style.copy(color = color.takeOrElse { ownColor }, textAlign = align, textDecoration = if (struck) TextDecoration.LineThrough else null),
        overflow = overflow,
        maxLines = maxLines,
        minLines = minLines,
    )
}

/** An address on one line; one that is too long loses its middle, so both its ends can be told apart. */
@Composable
internal fun EmailText(email: String, modifier: Modifier = Modifier, role: TextRole = TextRole.Body, color: Color = Color.Unspecified) =
    AppText(email, modifier, role, color, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)

/** An icon that only repeats the text next to it, so screen readers skip it. */
@Composable
internal fun AppIcon(icon: DrawableResource, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current, size: Dp = Dimens.icon) {
    Icon(painterResource(icon), contentDescription = null, modifier.size(size), tint)
}

/** A plant or scene drawing. It keeps its own colors in both themes and means nothing to a screen reader. */
@Composable
internal fun Artwork(drawing: DrawableResource, modifier: Modifier = Modifier, scale: ContentScale = ContentScale.Fit) {
    Image(painterResource(drawing), contentDescription = null, modifier, contentScale = scale)
}

internal fun Modifier.tagged(tag: String): Modifier = if (tag.isEmpty()) this else testTag(tag)

/** A screen reader reads this text out when it appears or changes. */
internal fun Modifier.announced(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }

/** [announced] for a [text] that changes where it stands: Compose reports a new text only when its size changes too, a new description always. */
internal fun Modifier.announcedInPlace(text: String): Modifier = announced().semantics { contentDescription = text }

/** A screen reader gets the full sentence [text] where the screen draws it short or in pieces. */
internal fun Modifier.spokenAs(text: String): Modifier = clearAndSetSemantics { this.text = AnnotatedString(text) }
