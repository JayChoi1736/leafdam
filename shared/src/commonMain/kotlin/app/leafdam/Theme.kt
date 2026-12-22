package app.leafdam

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.leafdam.resources.NotoSansKR_Bold
import app.leafdam.resources.NotoSansKR_Regular
import app.leafdam.resources.Res
import org.jetbrains.compose.resources.Font

/*
 * Every color, type, corner and spacing value of the app (docs/design.md). Screens and components
 * read them from MaterialTheme, [Spacing] and [Dimens]; no other file declares a color.
 */

private val Primary = Color(0xFF245744)
private val PrimaryContainer = Color(0xFFDCE9D8)
private val OnPrimary = Color(0xFFFFFFFF)
private val Surface = Color(0xFFFBFAF6)
private val SurfaceLow = Color(0xFFEFEEE9)
private val OnSurface = Color(0xFF202420)
private val OnSurfaceVariant = Color(0xFF50584F)
private val Outline = Color(0xFF70786F)
private val OutlineVariant = Color(0xFFD4D7CF)
private val Error = Color(0xFF9A2637)
private val OnError = Color(0xFFFFFFFF)

/**
 * System bars as ARGB for the activity: the screen's surface behind dark icons, whatever the system
 * theme is. [SystemBarFallbackColor] is for a bar that cannot draw dark icons (none from API 26).
 */
val SystemBarColor: Int = Surface.toArgb()
val SystemBarFallbackColor: Int = OnSurface.toArgb()

/**
 * Light only: the same palette in system dark mode, with no dynamic color. Slots the design does not
 * name point at a declared token, so nothing can draw a Material default color.
 */
private val LeafdamColors = lightColorScheme(
    primary = Primary,
    onPrimary = OnPrimary,
    primaryContainer = PrimaryContainer,
    onPrimaryContainer = Primary,
    inversePrimary = PrimaryContainer,
    secondary = Primary,
    onSecondary = OnPrimary,
    secondaryContainer = PrimaryContainer,
    onSecondaryContainer = Primary,
    tertiary = Primary,
    onTertiary = OnPrimary,
    tertiaryContainer = PrimaryContainer,
    onTertiaryContainer = Primary,
    background = Surface,
    onBackground = OnSurface,
    surface = Surface,
    onSurface = OnSurface,
    surfaceVariant = SurfaceLow,
    onSurfaceVariant = OnSurfaceVariant,
    surfaceTint = Primary,
    inverseSurface = OnSurface,
    inverseOnSurface = Surface,
    error = Error,
    onError = OnError,
    errorContainer = SurfaceLow,
    onErrorContainer = Error,
    outline = Outline,
    outlineVariant = OutlineVariant,
    scrim = OnSurface,
    surfaceBright = Surface,
    surfaceDim = SurfaceLow,
    surfaceContainerLowest = Surface,
    surfaceContainerLow = SurfaceLow,
    surfaceContainer = SurfaceLow,
    surfaceContainerHigh = SurfaceLow,
    surfaceContainerHighest = SurfaceLow,
)

/** 4dp: small state marks inside a pressable area. 8dp: buttons and inputs. 12dp: photos. List rows have no corner. */
private val LeafdamShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(4.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(12.dp),
)

/**
 * Five styles in sp: title 28/36, section 18/26, body 16/24, supporting 14/21, label 15/22.
 * Korean breaks between words rather than inside them, and digits keep one width so dates line up.
 */
private fun typography(family: FontFamily): Typography {
    fun style(size: Int, lineHeight: Int, weight: FontWeight, tracking: Float = 0f, lineBreak: LineBreak = LineBreak.Paragraph) =
        TextStyle(
            fontFamily = family,
            fontSize = size.sp,
            lineHeight = lineHeight.sp,
            fontWeight = weight,
            letterSpacing = tracking.sp,
            fontFeatureSettings = "tnum",
            localeList = LocaleList("ko"),
            lineBreak = lineBreak,
        )
    val title = style(28, 36, FontWeight.Bold, tracking = -0.4f, lineBreak = LineBreak.Heading)
    val section = style(18, 26, FontWeight.Bold, lineBreak = LineBreak.Heading)
    val body = style(16, 24, FontWeight.Normal)
    val supporting = style(14, 21, FontWeight.Normal)
    val label = style(15, 22, FontWeight.Bold)
    return Typography(
        displayLarge = title,
        displayMedium = title,
        displaySmall = title,
        headlineLarge = title,
        headlineMedium = title,
        headlineSmall = title,
        titleLarge = section,
        titleMedium = section,
        titleSmall = section,
        bodyLarge = body,
        bodyMedium = supporting,
        bodySmall = supporting,
        labelLarge = label,
        labelMedium = label,
        labelSmall = label,
    )
}

internal object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val gutter = 20.dp
    val section = 24.dp
    val xl = 32.dp
}

internal object Dimens {
    /** Smallest touch area of anything that can be pressed. */
    val touchTarget = 48.dp
    val icon = 24.dp
    val iconStroke = 2.dp
    val hairline = 1.dp

    /** Focus ring and the border of a field with an error. */
    val emphasis = 2.dp
    val photo = 160.dp

    /** A text action has no face, so its label starts almost at the text column. */
    val textActionInset = 2.dp

    /** Below this width, or from [stackFontScale] up, a row of actions becomes a column. */
    val stackWidth = 320.dp
    const val stackFontScale = 1.5f
}

/** Noto Sans KR 400 and 700 from the app's own files (SIL OFL 1.1, composeResources/files/NotoSansKR-OFL.txt). */
@Composable
fun LeafdamTheme(content: @Composable () -> Unit) {
    val regular = Font(Res.font.NotoSansKR_Regular, FontWeight.Normal)
    val bold = Font(Res.font.NotoSansKR_Bold, FontWeight.Bold)
    val typography = remember(regular, bold) { typography(FontFamily(regular, bold)) }
    MaterialTheme(colorScheme = LeafdamColors, typography = typography, shapes = LeafdamShapes, content = content)
}
