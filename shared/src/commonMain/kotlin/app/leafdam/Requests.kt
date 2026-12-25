package app.leafdam

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.design.ActionButton
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Motion
import app.leafdam.design.WhileOnTop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The requests a screen makes, one at a time. [running] is the tag of the button that started the one under way. */
@Stable
internal class Requests(private val scope: CoroutineScope) {
    var running by mutableStateOf<String?>(null)
        private set
    val busy: Boolean get() = running != null

    fun run(tag: String, block: suspend () -> Unit) {
        if (busy) return
        running = tag
        scope.launch {
            try {
                block()
            } finally {
                running = null
            }
        }
    }
}

@Composable
internal fun rememberRequests(): Requests {
    val scope = rememberCoroutineScope()
    return remember { Requests(scope) }
}

/** A button of a screen with [requests]: it turns and says [busyText] while its own runs, and waits for any other. */
@Composable
internal fun RequestButton(text: String, busyText: String, tag: String, requests: Requests, style: ButtonStyle, onClick: () -> Unit) {
    val running = requests.running
    ActionButton(
        if (running == tag) busyText else text,
        tag,
        Modifier.fillMaxWidth(),
        style,
        enabled = running == null,
        busy = running == tag,
        onClick = onClick,
    )
}

/**
 * Shows [page] of a screen. One of another [kind] fades in over the last, which takes no more taps, and
 * starts at its top. The last is still drawn meanwhile: [content] must go by the page it is given and
 * not by what the screen knows by then. What a page keeps is saved under its kind, so that is a plain value.
 */
@Composable
internal fun <T> PageSwitch(page: T, kind: (T) -> String, content: @Composable (T) -> Unit) {
    AnimatedContent(
        page,
        transitionSpec = { fadeIn(tween(Motion.CONTENT)) togetherWith fadeOut(tween(Motion.CONTENT)) },
        contentKey = kind,
    ) { shown -> WhileOnTop { content(shown) } }
}
