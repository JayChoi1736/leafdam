package app.leafdam.design

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp

/** One part of a [MovingColumn]. [key] says which part it is from one drawing to the next. */
internal class Block(val key: String, val content: @Composable () -> Unit)

private class Place(val block: Block, val visible: MutableTransitionState<Boolean>)

private class Places(var last: List<Place>)

/**
 * [blocks] under each other, each with [gap] below it. A block that comes makes room for itself, and
 * one that goes gives its room back, so what is below moves instead of jumping. The first drawing
 * stands still.
 */
@Composable
internal fun MovingColumn(blocks: List<Block>, gap: Dp = Spacing.lg) {
    val places = remember { Places(blocks.map { Place(it, MutableTransitionState(true)) }) }
    val now = places.last.changedTo(blocks)
    SideEffect { places.last = now }
    Column(Modifier.fillMaxWidth()) {
        now.forEach { place ->
            key(place.block.key) {
                AnimatedVisibility(
                    place.visible,
                    enter = fadeIn(tween(Motion.CONTENT)) + expandVertically(tween(Motion.CONTENT)),
                    exit = fadeOut(tween(Motion.CONTENT)) + shrinkVertically(tween(Motion.CONTENT)),
                ) { WhileOnTop { Box(Modifier.padding(bottom = gap)) { place.block.content() } } }
            }
        }
    }
}

/** [blocks] with their places, and between them those that are still on their way out, as they were last drawn. */
private fun List<Place>.changedTo(blocks: List<Block>): List<Place> {
    val known = associateBy { it.block.key }
    val next = blocks.mapTo(mutableListOf()) { block ->
        Place(block, (known[block.key]?.visible ?: MutableTransitionState(false)).apply { targetState = true })
    }
    val staying = blocks.mapTo(mutableSetOf()) { it.key }
    var above: String? = null
    for (place in this) {
        if (place.block.key !in staying) {
            place.visible.targetState = false
            if (place.visible.isIdle && !place.visible.currentState) continue
            next.add(next.indexOfFirst { it.block.key == above } + 1, place)
        }
        above = place.block.key
    }
    return next
}

/**
 * What comes or goes takes no touch meanwhile, so the second tap of a double tap does not land on
 * what follows. On its way out it is only a picture and says nothing to a screen reader.
 */
@Composable
internal fun AnimatedVisibilityScope.WhileOnTop(content: @Composable () -> Unit) {
    val leaving = transition.targetState == EnterExitState.PostExit
    val moving = leaving || transition.currentState != EnterExitState.Visible
    Box(
        (if (leaving) Modifier.clearAndSetSemantics {} else Modifier)
            .then(if (moving) Modifier.pointerInput(Unit) { dropTouches() } else Modifier),
    ) { content() }
}

private suspend fun PointerInputScope.dropTouches() = awaitPointerEventScope {
    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
}
