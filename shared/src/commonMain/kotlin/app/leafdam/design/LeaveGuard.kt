package app.leafdam.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * The way out of a form, for its back arrow and the system's back. With something [changed] it asks
 * first; "계속 편집", back and a tap outside keep the form as it is. While [busy] saving, back does
 * nothing. Returns what the back arrow calls.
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
        ConfirmDialog(
            title = "저장하지 않고 나갈까요?",
            text = "바꾼 내용이 아직 저장되지 않았어요. 전에 저장한 기록은 그대로예요.",
            confirm = DialogAction("변경 버리기", "leave-discard") {
                asking = false
                onLeave()
            },
            dismiss = DialogAction("계속 편집", "leave-stay") { asking = false },
            titleTag = "leave-question",
        )
    }
    return leave
}
