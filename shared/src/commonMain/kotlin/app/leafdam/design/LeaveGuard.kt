package app.leafdam.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * The way out of a form, for its back arrow and the system's back. With something [changed] it asks
 * first; "계속 편집", back and a tap outside keep the form as it is. While [busy] saving, back does
 * nothing. Returns what the back arrow calls. A form in a [BottomSheet] has this built in.
 */
@Composable
internal fun leaveGuard(changed: Boolean, busy: Boolean, onLeave: () -> Unit): () -> Unit {
    var asking by rememberSaveable { mutableStateOf(false) }
    val leave = {
        when {
            busy -> Unit
            changed -> asking = true
            else -> onLeave()
        }
    }
    BackHandler(enabled = changed || busy, onBack = leave)
    if (asking) {
        LeaveQuestion(
            onDiscard = {
                asking = false
                onLeave()
            },
            onStay = { asking = false },
        )
    }
    return leave
}

@Composable
internal fun LeaveQuestion(onDiscard: () -> Unit, onStay: () -> Unit) = ConfirmDialog(
    title = "입력한 내용을 버릴까요?",
    text = "아직 저장하지 않은 내용만 사라져요. 저장된 기록은 그대로예요.",
    confirm = DialogAction("변경 버리기", "leave-discard", onDiscard),
    dismiss = DialogAction("계속 편집", "leave-stay", onStay),
    titleTag = "leave-question",
)
