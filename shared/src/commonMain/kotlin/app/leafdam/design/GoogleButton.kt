package app.leafdam.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.leafdam.resources.GoogleSans
import app.leafdam.resources.Res
import app.leafdam.resources.google_g_dark
import app.leafdam.resources.google_g_light
import app.leafdam.ui.keepWords
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.painterResource

private class GoogleLook(val fill: Color, val stroke: Color, val content: Color, val mark: DrawableResource)

private val OnLight = GoogleLook(Color(0xFFFFFFFF), Color(0xFF747775), Color(0xFF1F1F1F), Res.drawable.google_g_light)
private val OnDark = GoogleLook(Color(0xFF131314), Color(0xFF8E918F), Color(0xFFE3E3E3), Res.drawable.google_g_dark)

private val HANGUL = Regex("[가-힣\u2060]+")

/**
 * The button that signs in with Google, in the look Google prescribes (docs/design.md). Its colors
 * and its mark stay as they are while it is pressed, when it draws a ring, and while it is not
 * [enabled]; a [BarStatus] above it says what is going on.
 */
@Composable
internal fun GoogleButton(text: String, tag: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val look = if (LocalDarkTheme.current) OnDark else OnLight
    val shape = Corners.pill
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val base = MaterialTheme.typography.bodyMedium
    val medium = Font(Res.font.GoogleSans, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500)))
    // Google Sans has no Hangul: those letters are drawn in the app's own typeface.
    val label = remember(text, base) {
        val drawn = keepWords(text)
        val hangul = SpanStyle(fontFamily = base.fontFamily, fontWeight = FontWeight.Normal)
        AnnotatedString(drawn, HANGUL.findAll(drawn).map { AnnotatedString.Range(hangul, it.range.first, it.range.last + 1) }.toList())
    }
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = Dimens.touchTarget)
            .clip(shape)
            .background(look.fill)
            .focusRing(interaction, shape)
            .border(Dimens.hairline, look.stroke, shape)
            .then(if (pressed) Modifier.border(Dimens.hairline + Dimens.emphasis, look.content, shape) else Modifier)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        Arrangement.spacedBy(10.dp),
        Alignment.CenterVertically,
    ) {
        Image(painterResource(look.mark), contentDescription = null, Modifier.size(20.dp))
        BasicText(
            label,
            Modifier.weight(1f).semantics { this.text = AnnotatedString(text) },
            style = base.copy(
                color = look.content,
                fontFamily = FontFamily(medium),
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        )
    }
}

/** What the request of the button below it is at. A screen reader reads it out; [turning] when that button shows no mark itself. */
@Composable
internal fun BarStatus(text: String, tag: String, turning: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.xs), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
        if (turning) TurningMark(LocalSupportingColor.current)
        AppText(text, Modifier.weight(1f).announcedInPlace(text).tagged(tag), TextRole.Supporting)
    }
}
