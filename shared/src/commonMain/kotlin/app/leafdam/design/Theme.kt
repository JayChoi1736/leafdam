package app.leafdam.design

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.leafdam.resources.NotoSansKR_Bold
import app.leafdam.resources.NotoSansKR_Regular
import app.leafdam.resources.Res
import org.jetbrains.compose.resources.Font

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * The theme choice of this device. [save] stores it and answers false when it could not; the screen
 * then goes back to the mode that is stored.
 */
@Stable
class ThemeSetting(initial: ThemeMode, private val save: suspend (ThemeMode) -> Boolean) {
    var mode by mutableStateOf(initial)
        private set

    suspend fun choose(next: ThemeMode): Boolean {
        val stored = mode
        if (next == stored) return true
        mode = next
        return save(next).also { saved -> if (!saved) mode = stored }
    }

    @Composable
    fun isDark(): Boolean = isDark(isSystemInDarkTheme())

    fun isDark(systemIsDark: Boolean): Boolean = when (mode) {
        ThemeMode.SYSTEM -> systemIsDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
}

private class Palette(
    val primary: Color,
    val onPrimary: Color,
    val background: Color,
    val surface: Color,
    val ink: Color,
    val muted: Color,
    val outline: Color,
    val line: Color,
    val container: Color,
    val onContainer: Color,
    val error: Color,
    val onError: Color,
    val errorContainer: Color,
    val inverse: Color,
    val onInverse: Color,
    val inversePrimary: Color,
    val skeleton: Color,
)

private val Light = Palette(
    primary = Color(0xFF08764A),
    onPrimary = Color(0xFFFFFFFF),
    background = Color(0xFFF3F6F4),
    surface = Color(0xFFFFFFFF),
    ink = Color(0xFF17251E),
    muted = Color(0xFF4E6256),
    outline = Color(0xFF788D7E),
    line = Color(0xFFD5DED7),
    container = Color(0xFFDCF6E6),
    onContainer = Color(0xFF075B38),
    error = Color(0xFFA82C3D),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE8EA),
    inverse = Color(0xFF20342A),
    onInverse = Color(0xFFF1FFF5),
    inversePrimary = Color(0xFF73E4A5),
    skeleton = Color(0xFFE8EDE9),
)

private val Dark = Palette(
    primary = Color(0xFF73E4A5),
    onPrimary = Color(0xFF082C1A),
    background = Color(0xFF121A16),
    surface = Color(0xFF1D2A22),
    ink = Color(0xFFEDF6EF),
    muted = Color(0xFFB3C7B9),
    outline = Color(0xFF8BA291),
    line = Color(0xFF38483E),
    container = Color(0xFF244535),
    onContainer = Color(0xFFA8EFC4),
    error = Color(0xFFFFABB5),
    onError = Color(0xFF48282F),
    errorContainer = Color(0xFF48282F),
    inverse = Color(0xFFD9F4E2),
    onInverse = Color(0xFF173324),
    inversePrimary = Color(0xFF08764A),
    skeleton = Color(0xFF2B3A31),
)

private fun Palette.scheme(base: ColorScheme) = base.copy(
    primary = primary,
    onPrimary = onPrimary,
    primaryContainer = container,
    onPrimaryContainer = onContainer,
    inversePrimary = inversePrimary,
    secondary = primary,
    onSecondary = onPrimary,
    secondaryContainer = container,
    onSecondaryContainer = onContainer,
    tertiary = primary,
    onTertiary = onPrimary,
    tertiaryContainer = container,
    onTertiaryContainer = onContainer,
    background = background,
    onBackground = ink,
    surface = surface,
    onSurface = ink,
    surfaceVariant = skeleton,
    onSurfaceVariant = muted,
    surfaceTint = primary,
    inverseSurface = inverse,
    inverseOnSurface = onInverse,
    error = error,
    onError = onError,
    errorContainer = errorContainer,
    onErrorContainer = error,
    outline = outline,
    outlineVariant = line,
    scrim = Color(0xFF08160F),
    surfaceBright = surface,
    surfaceDim = background,
    surfaceContainerLowest = surface,
    surfaceContainerLow = surface,
    surfaceContainer = surface,
    surfaceContainerHigh = surface,
    surfaceContainerHighest = skeleton,
)

private val LightColors = Light.scheme(lightColorScheme())
private val DarkColors = Dark.scheme(darkColorScheme())

/** The window behind the first frame, as ARGB for the activity. */
fun windowColor(dark: Boolean): Int = (if (dark) Dark else Light).background.toArgb()

private val LeafdamShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

internal object Corners {
    val pill = RoundedCornerShape(percent = 50)
    val frame = RoundedCornerShape(24.dp)
    val sheet = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
}

internal object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
}

internal object Dimens {
    val touchTarget = 48.dp
    val icon = 24.dp
    val hairline = 1.dp
    val emphasis = 2.dp
    val appBar = 58.dp
    val tabBar = 62.dp
    val maxContentWidth = 600.dp
    val contentTop = 18.dp
    val snackbarClearance = 96.dp

    const val LARGE_FONT_SCALE = 1.5f
}

/** Durations in ms. Compose drops them to nothing when the system removes animations. */
internal object Motion {
    const val SNACKBAR = 160
    const val CONTENT = 180
    const val SHEET = 240
    val slide = 8.dp
}

private object LeafdamMotion : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.SHEET)
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.CONTENT)
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.SHEET)
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.CONTENT)
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.CONTENT)
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.CONTENT)
}

private fun typography(family: FontFamily): Typography {
    fun style(size: Float, lineHeight: Float, bold: Boolean, tracking: Float = 0f, breaks: LineBreak = LineBreak.Paragraph) = TextStyle(
        fontFamily = family,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        letterSpacing = tracking.em,
        localeList = LocaleList("ko"),
        lineBreak = breaks,
    )

    val number = style(43f, 43f, bold = true, tracking = -0.04f, breaks = LineBreak.Heading)
    val headline = style(32f, 37.4f, bold = true, tracking = -0.045f, breaks = LineBreak.Heading)
    val section = style(22f, 27.5f, bold = true, tracking = -0.035f, breaks = LineBreak.Heading)
    val bar = style(20f, 24f, bold = true, tracking = -0.035f, breaks = LineBreak.Heading)
    val title = style(18f, 24.3f, bold = true, tracking = -0.025f, breaks = LineBreak.Heading)
    val body = style(16f, 23.2f, bold = false)
    val supporting = style(14f, 20.3f, bold = false)
    val caption = style(12f, 17.4f, bold = true)
    return Typography(
        displayLarge = number,
        displayMedium = number,
        displaySmall = number,
        headlineLarge = headline,
        headlineMedium = headline,
        headlineSmall = section,
        titleLarge = bar,
        titleMedium = title,
        titleSmall = title,
        bodyLarge = body,
        bodyMedium = supporting,
        bodySmall = supporting,
        labelLarge = body.copy(fontWeight = FontWeight.Bold),
        labelMedium = supporting.copy(fontWeight = FontWeight.Bold),
        labelSmall = caption,
    )
}

internal val LocalSupportingColor = staticCompositionLocalOf { Color.Unspecified }

/** Whether the dark theme is on, for what does not take its colors from the theme. */
internal val LocalDarkTheme = staticCompositionLocalOf { false }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeafdamTheme(dark: Boolean, content: @Composable () -> Unit) {
    val regular = Font(Res.font.NotoSansKR_Regular, FontWeight.Normal)
    val bold = Font(Res.font.NotoSansKR_Bold, FontWeight.Bold)
    val typography = remember(regular, bold) { typography(FontFamily(regular, bold)) }
    val colors = if (dark) DarkColors else LightColors
    val pressed = if (dark) 0.15f else 0.10f
    MaterialTheme(colorScheme = colors, motionScheme = LeafdamMotion, shapes = LeafdamShapes, typography = typography) {
        CompositionLocalProvider(
            LocalContentColor provides colors.onSurface,
            LocalSupportingColor provides colors.onSurfaceVariant,
            LocalDarkTheme provides dark,
            LocalRippleConfiguration provides RippleConfiguration(
                rippleAlpha = RippleAlpha(draggedAlpha = pressed, focusedAlpha = pressed, hoveredAlpha = pressed / 2, pressedAlpha = pressed),
            ),
            content = content,
        )
    }
}
