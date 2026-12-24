package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.leafdam.data.SyncState
import app.leafdam.design.ActionButton
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Lead
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.syncLabel
import kotlin.coroutines.cancellation.CancellationException

@Composable
internal fun StatusLine(text: String, tag: String, failed: Boolean) {
    val announced = if (failed) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    AppText(text, announced.tagged(tag), if (failed) TextRole.Error else TextRole.Supporting)
}

/** Where a record stands on its way to the server; nothing when it is there or has no account. */
@Composable
internal fun SyncLine(state: SyncState?, tag: String) {
    if (state == null) return
    StatusLine(syncLabel(state), tag, failed = state == SyncState.FAILED || state == SyncState.REJECTED)
}

/** Runs [change] and answers what it has to say, or that nothing could be saved. */
internal suspend fun messageOf(change: suspend () -> String?): String? = try {
    change()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    MESSAGE_SAVE_FAILED
}

/** After a card left a list the next one stands where it was. The second tap of a double tap is over by then. */
internal const val SETTLE_MILLIS = 300L

/** In place of a screen's content when its plant or record is gone. */
@Composable
internal fun Gone(title: String, navigator: ScreenNavigator) {
    Lead(title, "다른 기기에서 지웠을 수 있어요.")
    ActionButton("돌아가기", "dismiss", Modifier.fillMaxWidth(), ButtonStyle.Filled, onClick = navigator::back)
}

internal const val PLANT_GONE = "식물을 찾을 수 없어요"
