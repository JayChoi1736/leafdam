package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Modifier
import app.leafdam.data.SyncState
import app.leafdam.design.announced
import app.leafdam.design.ActionButton
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.EmptyState
import app.leafdam.design.Notice
import app.leafdam.design.TextRole
import app.leafdam.design.scrolledTo
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.syncLabel
import kotlin.coroutines.cancellation.CancellationException

@Composable
internal fun StatusLine(text: String, tag: String, failed: Boolean, modifier: Modifier = Modifier) {
    val announced = if (failed) modifier.announced() else modifier
    AppText(text, announced.tagged(tag), if (failed) TextRole.Error else TextRole.Supporting)
}

/**
 * What a tap had to say; not [failed] when the user stopped it themselves. The same words said again
 * are a new answer; words kept over a rotation are not.
 */
internal class Answer(val text: String, val failed: Boolean = true, val isNew: Boolean = true) {
    companion object {
        val Saver = listSaver<Answer?, Any>(
            save = { answer -> if (answer == null) emptyList() else listOf(answer.text, answer.failed) },
            restore = { (text, failed) -> Answer(text as String, failed as Boolean, isNew = false) },
        )
    }
}

/** Brings a new [answer] into sight: the button it answers may be at the other end of the page. */
@Composable
internal fun Modifier.showing(answer: Answer): Modifier = scrolledTo(answer.takeIf { it.isNew })

/** [answer] to a button of the page. */
@Composable
internal fun AnswerNotice(answer: Answer, tag: String) =
    Notice(answer.text, Res.drawable.leafdam_ic_info, Modifier.showing(answer), tag, problem = answer.failed, news = true)

/** Why a button inside a card changed nothing. */
@Composable
internal fun AnswerLine(answer: Answer, tag: String) = StatusLine(answer.text, tag, failed = true, Modifier.showing(answer))

/** Where a record stands on its way to the server; nothing when it is there or has no account. */
@Composable
internal fun SyncLine(state: SyncState?, tag: String) {
    if (state == null) return
    StatusLine(syncLabel(state), tag, failed = state == SyncState.FAILED || state == SyncState.REJECTED)
}

/** Runs [change] and answers what it has to say, or that nothing could be saved. */
internal suspend fun messageOf(change: suspend () -> String?): Answer? = try {
    change()?.let(::Answer)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Answer(MESSAGE_SAVE_FAILED)
}

/** After a card left a list the next one stands where it was. The second tap of a double tap is over by then. */
internal const val SETTLE_MILLIS = 300L

/** In place of a screen's content when its plant or record is gone. */
@Composable
internal fun Gone(title: String, navigator: ScreenNavigator) =
    EmptyState(title, "다른 기기에서 지웠을 수 있어요.", "gone", Res.drawable.leafdam_scene_problem) {
        ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back)
    }

internal const val PLANT_GONE = "식물을 찾을 수 없어요"
