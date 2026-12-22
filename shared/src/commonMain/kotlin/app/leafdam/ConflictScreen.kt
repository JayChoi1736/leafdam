package app.leafdam

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.EditConflict
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.ui.CONFLICTS_NONE
import app.leafdam.ui.CONFLICT_SCREEN_INTRO
import app.leafdam.ui.CONFLICT_SCREEN_TITLE
import app.leafdam.ui.MESSAGE_CONFLICT_GONE
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.conflictRecordLabel
import app.leafdam.ui.conflictValueText
import app.leafdam.ui.deleteChoiceLabel
import app.leafdam.ui.deleteConflictHint
import app.leafdam.ui.deleteConflictText
import app.leafdam.ui.deleteConflictTitle
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/**
 * CF-1: each record of the plant whose change met another device's newer one on the server, with
 * both values in full. The user takes one whole value per record; nothing is merged. Picking this
 * device's value sends it again, the other device's value replaces this one here. CF-2, CF-3: each
 * deletion that met another device's change, with what was changed and both ways out. A plant
 * this device deleted is reached from the home screen and shown by the server's name. Goes back
 * once nothing is left to pick, or home when the plant is gone from this screen.
 */
@Composable
internal fun ConflictScreen(
    plantId: Long,
    plants: PlantRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    today: Today,
    navigator: Navigator,
) {
    var reload by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val plant = produceState<Plant?>(null, plantId, reload) { value = plants.get(plantId) }.value
    val list = produceState<List<EditConflict>?>(null, plantId, reload) { value = conflicts.forPlant(plantId) }.value
    val deletions = produceState<List<DeleteConflict>?>(null, plantId, reload) { value = deletes.forPlant(plantId) }.value

    fun pick(resolve: suspend () -> Boolean) {
        if (busy) return // a second tap before the first pick is saved is dropped
        busy = true
        scope.launch {
            message = try {
                if (resolve()) null else MESSAGE_CONFLICT_GONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            busy = false
            when {
                message != null -> reload++
                plants.get(plantId) == null -> navigator.showHome()
                conflicts.forPlant(plantId).isEmpty() && deletes.forPlant(plantId).isEmpty() -> navigator.back()
                else -> reload++
            }
        }
    }

    ScreenColumn {
        Title(CONFLICT_SCREEN_TITLE)
        (plant?.name ?: deletions?.firstOrNull()?.plantName)?.let { BasicText(it, style = BodyStyle.copy(fontWeight = FontWeight.Bold)) }
        if (!list.isNullOrEmpty()) BasicText(CONFLICT_SCREEN_INTRO, style = SecondaryStyle)
        message?.let { BasicText(it, Modifier.testTag("conflict-message"), style = ErrorStyle) }
        if (list != null && deletions != null) {
            if (list.isEmpty() && deletions.isEmpty()) BasicText(CONFLICTS_NONE, Modifier.testTag("conflicts-none"), style = SecondaryStyle)
            list.forEachIndexed { index, conflict ->
                Section(conflictRecordLabel(conflict.mine))
                BasicText(
                    "이 기기 값: ${conflictValueText(conflict.mine, today.zone)}",
                    Modifier.testTag("conflict-mine-$index"),
                    style = BodyStyle,
                )
                BasicText(
                    "다른 기기 값: ${conflictValueText(conflict.theirs, today.zone)}",
                    Modifier.testTag("conflict-theirs-$index"),
                    style = BodyStyle,
                )
                ActionButton("이 기기 값 사용", "keep-mine-$index", enabled = !busy) { pick { conflicts.resolve(conflict, ConflictChoice.MINE) } }
                ActionButton("다른 기기 값 사용", "take-theirs-$index", enabled = !busy) { pick { conflicts.resolve(conflict, ConflictChoice.THEIRS) } }
            }
            deletions.forEachIndexed { index, conflict ->
                Section(deleteConflictTitle(conflict.kind))
                BasicText(deleteConflictText(conflict, today.zone), Modifier.testTag("deletion-$index"), style = BodyStyle)
                BasicText(deleteConflictHint(conflict.kind), style = SecondaryStyle)
                for ((choice, tag) in listOf(DeleteChoice.KEEP to "deletion-keep-$index", DeleteChoice.DELETE to "deletion-delete-$index")) {
                    ActionButton(deleteChoiceLabel(conflict.kind, choice), tag, enabled = !busy) {
                        pick {
                            deletes.resolve(conflict, choice)?.also { dropped -> dropped.forEach { photos.delete(it) } } != null
                        }
                    }
                }
            }
        }
        ActionButton("돌아가기", "dismiss") { navigator.back() }
    }
}
