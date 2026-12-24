package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.EditConflict
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.HeroCard
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class ConflictData(val plant: Plant?, val edits: List<EditConflict>, val deletions: List<DeleteConflict>)

/**
 * CF-1: each record of the plant whose change met another device's newer one on the server, with
 * both values in full. The user takes one whole value per record; nothing is merged. Picking this
 * device's value sends it again, the other device's value replaces this one here. CF-2, CF-3: each
 * deletion that met another device's change, with what was changed and both ways out. A plant
 * this device deleted is reached from the plant list and shown by the server's name. Goes back
 * once nothing is left to pick, or to the plant list when the plant is gone from this screen.
 */
@Composable
internal fun ConflictScreen(
    plantId: Long,
    plants: PlantRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    today: Today,
    navigator: ScreenNavigator,
) {
    var message by remember { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    suspend fun load() = ConflictData(plants.get(plantId), conflicts.forPlant(plantId), deletes.forPlant(plantId))
    var loaded by remember { mutableStateOf<ConflictData?>(null) }
    LaunchedEffect(plantId) {
        snackbars.dropUndo()
        loaded = load()
    }
    val data = loaded
    val leave = leaveGuard(changed = false, saving, navigator::back)

    fun pick(resolve: suspend () -> Boolean) {
        if (locked) return // a second tap before the first pick is saved is dropped
        locked = true
        saving = true
        scope.launch {
            message = messageOf { if (resolve()) null else MESSAGE_CONFLICT_GONE }
            val left = load()
            if (message == null) {
                snackbars.show("고른 내용으로 저장했어요.")
                if (left.plant == null) return@launch navigator.showPlants()
                if (left.edits.isEmpty() && left.deletions.isEmpty()) return@launch navigator.back()
            }
            loaded = left
            saving = false
            delay(SETTLE_MILLIS)
            locked = false
        }
    }

    ScreenScaffold(CONFLICT_SCREEN_TITLE, onBack = leave, loading = data == null) {
        if (data == null) return@ScreenScaffold
        (data.plant?.name ?: data.deletions.firstOrNull()?.plantName)?.let { Lead(it) }
        if (data.edits.isNotEmpty()) AppText(CONFLICT_SCREEN_INTRO, role = TextRole.Supporting)
        message?.let { AnswerNotice(it, "conflict-message", failed = it.text == MESSAGE_SAVE_FAILED) }
        if (data.edits.isEmpty() && data.deletions.isEmpty()) {
            AppCard { AppText(CONFLICTS_NONE, Modifier.tagged("conflicts-none")) }
            ActionButton("돌아가기", "dismiss", Modifier.fillMaxWidth(), ButtonStyle.Filled, onClick = navigator::back)
        }
        data.edits.forEachIndexed { index, conflict ->
            SectionHead(conflictRecordLabel(conflict.mine))
            HeroCard {
                AppText("이 기기", role = TextRole.Strong)
                AppText(conflictValueText(conflict.mine, today), Modifier.tagged("conflict-mine-$index"))
                ActionButton("이 기기 값 남기기", "keep-mine-$index", Modifier.fillMaxWidth(), ButtonStyle.Outlined, enabled = !locked) {
                    pick { conflicts.resolve(conflict, ConflictChoice.MINE) }
                }
            }
            AppCard {
                AppText("다른 기기", role = TextRole.Strong)
                AppText(conflictValueText(conflict.theirs, today), Modifier.tagged("conflict-theirs-$index"))
                ActionButton("다른 기기 값 남기기", "take-theirs-$index", Modifier.fillMaxWidth(), ButtonStyle.Outlined, enabled = !locked) {
                    pick { conflicts.resolve(conflict, ConflictChoice.THEIRS) }
                }
            }
        }
        data.deletions.forEachIndexed { index, conflict ->
            SectionHead(deleteConflictTitle(conflict.kind))
            AppCard {
                AppText(deleteConflictText(conflict, today), Modifier.tagged("deletion-$index"))
                AppText(deleteConflictHint(conflict.kind), role = TextRole.Supporting)
                for ((choice, tag) in listOf(DeleteChoice.KEEP to "deletion-keep-$index", DeleteChoice.DELETE to "deletion-delete-$index")) {
                    val style = when {
                        choice == DeleteChoice.DELETE -> ButtonStyle.Destructive
                        index == 0 -> ButtonStyle.Filled
                        else -> ButtonStyle.Outlined
                    }
                    ActionButton(deleteChoiceLabel(conflict.kind, choice), tag, Modifier.fillMaxWidth(), style, enabled = !locked) {
                        pick {
                            deletes.resolve(conflict, choice)?.also { dropped -> dropped.forEach { photos.delete(it) } } != null
                        }
                    }
                }
            }
        }
    }
}
