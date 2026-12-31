package app.leafdam

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.design.ActionButton
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Motion
import app.leafdam.design.WhileOnTop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The requests a screen makes, one at a time. [running] is the tag of the button that started the one
 * under way. A request ends with its activity, for example when the phone turns dark. [underWay] is
 * kept beyond that, so the new screen knows from [interrupted] which one never got its answer.
 */
@Stable
internal class Requests(private val scope: CoroutineScope, private val underWay: MutableState<String?>) {
    var running by mutableStateOf<String?>(null)
        private set
    var interrupted by mutableStateOf(underWay.value)
        private set
    val busy: Boolean get() = running != null
    private var job: Job? = null

    fun run(tag: String, block: suspend () -> Unit) {
        if (busy) return
        running = tag
        underWay.value = tag
        interrupted = null
        job = scope.launch {
            try {
                block()
            } finally {
                running = null
                underWay.value = null
            }
        }
    }

    /** Ends the request under way; it gives no answer. */
    fun stop() {
        job?.cancel()
    }

    /** The user was told about the [interrupted] request, or its answer no longer matters. */
    fun forgetInterrupted() {
        interrupted = null
        if (!busy) underWay.value = null
    }
}

@Composable
internal fun rememberRequests(): Requests {
    val scope = rememberCoroutineScope()
    val underWay = rememberSaveable { mutableStateOf<String?>(null) }
    return remember { Requests(scope, underWay) }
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
