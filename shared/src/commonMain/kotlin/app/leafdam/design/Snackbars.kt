package app.leafdam.design

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SHOWN_MILLIS = 4_000L
private const val SHOWN_WITH_ACTION_MILLIS = 7_000L

/** What 되돌리기 takes back: the watering event or care completion [recordId]. */
internal data class Undo(val kind: Kind, val recordId: String) {
    enum class Kind { WATERING, CARE }
}

/** [aboutRecords] is false for what may stay when another account's records come on screen. */
internal class Snack(val text: String, val undo: Undo?, val aboutRecords: Boolean)

private val SnackSaver = listSaver<Snack?, String>(
    save = { snack -> snack?.run { listOf(text, aboutRecords.toString()) + (undo?.run { listOf(kind.name, recordId) } ?: emptyList()) } ?: emptyList() },
    restore = { saved ->
        val undo = if (saved.size == 4) Undo(Undo.Kind.valueOf(saved[2]), saved[3]) else null
        if (saved.isEmpty()) null else Snack(saved[0], undo, saved[1].toBoolean())
    },
)

/**
 * The app's one message at a time. It outlives the screen that caused it, so "saved" is still there
 * after a form closed, and a rotation. A new message takes the place of the last one.
 */
@Stable
internal class Snackbars(state: MutableState<Snack?>, private val takeBack: (Undo) -> Unit) {
    var current by state
        private set

    /** With [undo] the message has the button 되돌리기, which works once, whatever screen is open by then. */
    fun show(text: String, undo: Undo? = null, aboutRecords: Boolean = true) {
        current = Snack(text, undo, aboutRecords)
    }

    fun undo(snack: Snack) {
        if (current !== snack || snack.undo == null) return
        current = null
        takeBack(snack.undo)
    }

    fun dismiss(snack: Snack) {
        if (current === snack) current = null
    }

    /** For a form that shows a value the undo would change under it. */
    fun dropUndo() {
        if (current?.undo != null) current = null
    }

    fun dropRecords() {
        if (current?.aboutRecords == true) current = null
    }
}

/** The messages of the app, for the screens and [ScreenScaffold]. */
internal val LocalSnackbars = staticCompositionLocalOf<Snackbars> { error("No Snackbars provided") }

/**
 * [Snackbars] for the app. Each message leaves by itself, later when the user asked the system for
 * more time. [takeBack] undoes a record and answers what to say about it.
 */
@Composable
internal fun rememberSnackbars(takeBack: suspend (Undo) -> String): Snackbars {
    val scope = rememberCoroutineScope()
    val state = rememberSaveable(stateSaver = SnackSaver) { mutableStateOf(null) }
    val undo by rememberUpdatedState(takeBack)
    val snackbars = remember {
        lateinit var created: Snackbars
        created = Snackbars(state) { scope.launch { created.show(undo(it)) } }
        created
    }
    val accessibility = LocalAccessibilityManager.current
    val snack = snackbars.current
    LaunchedEffect(snack) {
        if (snack == null) return@LaunchedEffect
        val hasAction = snack.undo != null
        val millis = if (hasAction) SHOWN_WITH_ACTION_MILLIS else SHOWN_MILLIS
        delay(accessibility?.calculateRecommendedTimeoutMillis(millis, containsText = true, containsControls = hasAction) ?: millis)
        snackbars.dismiss(snack)
    }
    return snackbars
}

@Composable
internal fun SnackbarHost(snackbars: Snackbars, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    AnimatedContent(
        snackbars.current,
        modifier.fillMaxWidth().padding(Spacing.md),
        transitionSpec = {
            fadeIn(tween(Motion.SNACKBAR)) + slideInVertically(tween(Motion.SNACKBAR)) { it / 4 } togetherWith
                fadeOut(tween(Motion.SNACKBAR)) + slideOutVertically(tween(Motion.SNACKBAR)) { it / 4 }
        },
        contentAlignment = Alignment.BottomCenter,
    ) { snack ->
        if (snack == null) return@AnimatedContent
        Box(Modifier.fillMaxWidth(), Alignment.Center) {
            Row(
                Modifier.widthIn(max = Dimens.maxContentWidth).fillMaxWidth().defaultMinSize(minHeight = 52.dp)
                    .shadow(3.dp, MaterialTheme.shapes.medium).clip(MaterialTheme.shapes.medium).background(colors.inverseSurface)
                    .pointerInput(Unit) {} // a tap beside 되돌리기 must not reach the button behind the message
                    .padding(start = Spacing.lg, end = Spacing.xs),
                Arrangement.spacedBy(Spacing.sm),
                Alignment.CenterVertically,
            ) {
                AppText(
                    snack.text,
                    Modifier.weight(1f).padding(vertical = Spacing.md).semantics { liveRegion = LiveRegionMode.Polite }.tagged("snackbar"),
                    TextRole.Supporting,
                    colors.inverseOnSurface,
                )
                if (snack.undo != null) {
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        Modifier.defaultMinSize(Dimens.touchTarget, Dimens.touchTarget).clip(MaterialTheme.shapes.small)
                            .clickable(interaction, ripple(), role = Role.Button) { snackbars.undo(snack) }
                            .tagged("snackbar-action").padding(horizontal = Spacing.md),
                        Alignment.Center,
                    ) { AppText("되돌리기", role = TextRole.Strong, color = colors.inversePrimary) }
                }
            }
        }
    }
}
