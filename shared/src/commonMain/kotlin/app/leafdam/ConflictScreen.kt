package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.EditConflict
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.ChoiceRows
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.LocalSupportingColor
import app.leafdam.design.MainActionBar
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.ui.CONFLICTS_NONE
import app.leafdam.ui.CONFLICT_GONE
import app.leafdam.ui.CONFLICT_KEPT_UNTIL_PICKED
import app.leafdam.ui.CONFLICT_SCREEN_TITLE
import app.leafdam.ui.EDIT_CONFLICT_TITLE
import app.leafdam.ui.EDIT_SAME_DONE
import app.leafdam.ui.EDIT_SAME_KEEP
import app.leafdam.ui.EDIT_SAME_TITLE
import app.leafdam.ui.EMPTY_VALUE
import app.leafdam.ui.RecordField
import app.leafdam.ui.conflictChoiceDone
import app.leafdam.ui.conflictChoiceEffect
import app.leafdam.ui.conflictChoiceLabel
import app.leafdam.ui.conflictRecordName
import app.leafdam.ui.deleteChoiceDone
import app.leafdam.ui.deleteChoiceEffect
import app.leafdam.ui.deleteChoiceLabel
import app.leafdam.ui.deleteChoiceQuestion
import app.leafdam.ui.deleteConflictSides
import app.leafdam.ui.deleteConflictText
import app.leafdam.ui.deleteConflictTitle
import app.leafdam.ui.editConflictText
import app.leafdam.ui.recordFields
import kotlinx.coroutines.launch

/** The longest value that still reads well in half the width of a phone. */
private const val SHORT_VALUE = 40

private val RecordField.isLong: Boolean get() = value.orEmpty().length > SHORT_VALUE

/** One way to settle a [Comparison]. [loss]: asked first, as this way deletes something. [take] answers false when the question is out of date. */
private class WayOut(
    val tag: String,
    val label: String,
    val effect: String,
    val done: String,
    val loss: Pair<String, String>? = null,
    val take: suspend () -> Boolean,
)

/**
 * One record, or the plant itself, that waits for the user (CF-1, CF-2, CF-3). [id] changes with what
 * either side holds. [theirs] is null when both sides hold the same and there is nothing to compare.
 */
private class Comparison(
    val id: String,
    val about: String,
    val title: String,
    val text: String,
    val mine: List<RecordField>,
    val theirs: List<RecordField>?,
    val ways: List<WayOut>,
)

private class ConflictData(val plantId: Long, val plantName: String?, val cover: String?, val plantIsHere: Boolean, val questions: List<Comparison>)

private sealed interface ConflictPage {
    data object Loading : ConflictPage

    /** The question was settled or changed elsewhere before the pick. */
    class Gone(val moreLeft: Boolean) : ConflictPage

    data object NothingLeft : ConflictPage

    class Compare(val data: ConflictData, val question: Comparison) : ConflictPage
}

/**
 * The records of one plant that this device and another one both changed or deleted, one at a time:
 * what each side holds, and the two ways out (docs/sync-conflicts.md). Nothing is picked for the
 * user and nothing is merged; until the button is pressed both sides stay. A way out that deletes
 * asks once more. A plant this device deleted is reached from 내 식물 and shown by the server's name.
 * Goes back once nothing is left to pick, or to the plant list when the plant is gone from here.
 */
@Composable
internal fun ConflictScreen(
    plantId: Long,
    plants: PlantRepository,
    growth: GrowthRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    today: Today,
    navigator: ScreenNavigator,
) {
    var loaded by remember { mutableStateOf<ConflictData?>(null) }
    var gone by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    // The question's id and the way's tag: a pick never carries over to other values of the record.
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var asking by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    suspend fun load(): ConflictData {
        val plant = plants.get(plantId)
        val deletions = deletes.forPlant(plantId)
        val questions = conflicts.forPlant(plantId).map { questionOf(it, conflicts, today) } + deletions.map { questionOf(it, deletes, photos, today) }
        return ConflictData(plantId, plant?.name ?: deletions.firstOrNull()?.plantName, growth.covers()[plantId], plant != null, questions)
    }
    LaunchedEffect(plantId) {
        snackbars.dropUndo()
        loaded = load()
    }

    fun settle(way: WayOut) {
        if (saving) return
        saving = true
        failed = null
        scope.launch {
            var outOfDate = false
            failed = messageOf {
                outOfDate = !way.take()
                null
            }
            if (failed == null) {
                asking = false
                val left = load()
                if (!outOfDate) {
                    snackbars.show(way.done)
                    if (!left.plantIsHere) return@launch navigator.showPlants()
                    if (left.questions.isEmpty()) return@launch navigator.back()
                }
                picked = null
                gone = outOfDate
                loaded = left
            }
            saving = false
        }
    }

    val leave = leaveGuard(changed = false, saving, navigator::back)
    val data = loaded
    val page = when {
        data == null -> ConflictPage.Loading
        gone -> ConflictPage.Gone(data.questions.isNotEmpty())
        data.questions.isEmpty() -> ConflictPage.NothingLeft
        else -> ConflictPage.Compare(data, data.questions.firstOrNull { it.id == openId } ?: data.questions.first())
    }
    PageSwitch(page, kind = { it.kind() }) { shown ->
        when (shown) {
            ConflictPage.Loading -> ScreenScaffold(CONFLICT_SCREEN_TITLE, leave, loading = true) {}
            is ConflictPage.Gone -> ScreenScaffold(CONFLICT_SCREEN_TITLE, leave) {
                EmptyState(CONFLICT_GONE, "다른 기기에서 먼저 고쳤을 수 있어요. 아무것도 바꾸지 않았어요.", "conflict-gone", Res.drawable.leafdam_scene_problem, news = true) {
                    if (shown.moreLeft) {
                        ActionButton("다시 비교하기", "compare-again", it, ButtonStyle.Filled) { gone = false }
                    } else {
                        ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back)
                    }
                }
            }
            ConflictPage.NothingLeft -> ScreenScaffold(CONFLICT_SCREEN_TITLE, leave) {
                EmptyState(CONFLICTS_NONE, "모든 기기에서 쓸 기록이 정해졌어요.", "conflicts-none", Res.drawable.leafdam_scene_all_done) {
                    ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back)
                }
            }
            is ConflictPage.Compare -> {
                val question = shown.question
                val way = question.ways.singleOrNull() ?: question.ways.firstOrNull { "${question.id} ${it.tag}" == picked }
                ComparePage(
                    shown.data, question, way, saving, failed.takeIf { !asking }, photos, leave,
                    onOpen = {
                        openId = it
                        failed = null
                    },
                    onPick = {
                        picked = "${question.id} ${it.tag}"
                        failed = null
                    },
                    onSettle = { if (way?.loss != null) asking = true else way?.let(::settle) },
                )
                val loss = way?.loss
                if (asking && loss != null) {
                    ConfirmDialog(
                        loss.first,
                        loss.second,
                        DialogAction(if (question.about == PLANT) "식물 삭제하기" else "기록 지우기", "confirm-deletion") { settle(way) },
                        DialogAction("다시 비교하기", "dismiss-deletion") {
                            asking = false
                            failed = null
                        },
                        textTag = "deletion-question",
                        busy = saving,
                        problem = failed?.text,
                        problemTag = "conflict-message",
                    )
                }
            }
        }
    }
}

private fun ConflictPage.kind(): String = when (this) {
    ConflictPage.Loading -> "loading"
    is ConflictPage.Gone -> "gone"
    ConflictPage.NothingLeft -> "nothing-left"
    is ConflictPage.Compare -> question.id
}

/** What a question about the whole plant calls it. */
private const val PLANT = "식물"

/** Only what differs is compared; two records that look the same but are not are shown whole. */
private fun questionOf(conflict: EditConflict, conflicts: SyncConflicts, today: Today): Comparison {
    val id = "edit-${conflict.seq}-${conflict.answer.hashCode()}"
    val name = conflictRecordName(conflict.mine, today)
    val text = editConflictText(conflict.mine, conflict.theirs, today)
    val mine = recordFields(conflict.mine, today)
    val theirs = recordFields(conflict.theirs, today)
    if (conflict.mine == conflict.theirs) {
        val keep = WayOut("keep-same", EDIT_SAME_KEEP, "", EDIT_SAME_DONE) { conflicts.resolve(conflict, ConflictChoice.MINE) }
        return Comparison(id, name, EDIT_SAME_TITLE, text, mine, theirs = null, listOf(keep))
    }
    val shown = mine.zip(theirs).filter { (here, there) -> here != there }.ifEmpty { mine.zip(theirs) }
    return Comparison(
        id, name, EDIT_CONFLICT_TITLE, text, shown.map { it.first }, shown.map { it.second },
        listOf(ConflictChoice.MINE to "keep-mine", ConflictChoice.THEIRS to "take-theirs").map { (choice, tag) ->
            WayOut(tag, conflictChoiceLabel(choice), conflictChoiceEffect(choice), conflictChoiceDone(choice)) { conflicts.resolve(conflict, choice) }
        },
    )
}

private fun questionOf(conflict: DeleteConflict, deletes: DeleteConflicts, photos: GrowthPhotos, today: Today): Comparison {
    val kind = conflict.kind
    val (mine, theirs) = deleteConflictSides(conflict, today)
    return Comparison(
        "delete-${conflict.items.map { it.seq to it.answer }.hashCode()}",
        conflict.values?.let { conflictRecordName(it, today) } ?: PLANT,
        deleteConflictTitle(kind), deleteConflictText(kind), mine, theirs,
        listOf(DeleteChoice.KEEP to "deletion-keep", DeleteChoice.DELETE to "deletion-delete").map { (choice, tag) ->
            WayOut(
                tag, deleteChoiceLabel(kind, choice), deleteChoiceEffect(kind, choice), deleteChoiceDone(conflict, choice),
                loss = deleteChoiceQuestion(conflict).takeIf { choice == DeleteChoice.DELETE },
            ) { deletes.resolve(conflict, choice)?.also { dropped -> dropped.forEach { photos.delete(it) } } != null }
        },
    )
}

@Composable
private fun ComparePage(
    data: ConflictData,
    question: Comparison,
    way: WayOut?,
    saving: Boolean,
    failed: Answer?,
    photos: GrowthPhotos,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onPick: (WayOut) -> Unit,
    onSettle: () -> Unit,
) = ScreenScaffold(
    CONFLICT_SCREEN_TITLE,
    onBack,
    bottomBar = {
        MainActionBar { modifier ->
            val text = if (saving) "저장 중" else way?.label ?: "아래에서 남길 내용을 골라 주세요"
            ActionButton(text, "conflict-apply", modifier, ButtonStyle.Filled, enabled = way != null, busy = saving, onClick = onSettle)
        }
    },
) {
    if (data.questions.size > 1) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            AppText("확인할 기록 ${data.questions.size}건", Modifier.tagged("conflict-count"), TextRole.Strong)
            ChoiceChips(data.questions.mapIndexed { index, it -> Choice(it.id, it.about, "conflict-$index") }, question.id, enabled = !saving, onPick = onOpen)
        }
    }
    Lead(question.title, question.text, titleTag = "conflict-title", supportingTag = "conflict-text")
    failed?.let { AnswerNotice(it, "conflict-message") }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
        PlantPicture(data.plantName.orEmpty(), data.cover, photos, reloadKey = 0, Modifier.size(56.dp))
        Column(Modifier.weight(1f)) {
            data.plantName?.let { AppText(it, Modifier.tagged("conflict-plant"), TextRole.Title, maxLines = 2) }
            if (question.about != PLANT) AppText(question.about, Modifier.tagged("conflict-record"), TextRole.Supporting)
        }
    }
    if (question.theirs == null) {
        Side("두 기기", question.mine, question.mine, "conflict-same")
        return@ScreenScaffold
    }
    Sides(question.mine, question.theirs)
    AppCard {
        AppText("무엇을 남길까요?", role = TextRole.Title)
        AppText(CONFLICT_KEPT_UNTIL_PICKED, role = TextRole.Supporting)
        ChoiceRows(question.ways.map { Choice(it, it.label, it.tag) to it.effect }, way, enabled = !saving, onPick = onPick)
    }
}

/** Both sides next to each other; one over the other when a value is long or the letters are large. */
@Composable
private fun Sides(mine: List<RecordField>, theirs: List<RecordField>) {
    val beside = LocalDensity.current.fontScale < Dimens.LARGE_FONT_SCALE && (mine + theirs).none { it.isLong }
    if (beside) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), Arrangement.spacedBy(Spacing.sm)) {
            Side("이 기기", mine, theirs, "conflict-mine", Modifier.weight(1f).fillMaxHeight())
            Side("다른 기기", theirs, mine, "conflict-theirs", Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Side("이 기기", mine, theirs, "conflict-mine")
            Side("다른 기기", theirs, mine, "conflict-theirs")
        }
    }
}

/** What one device holds, in full. A value the [other] side does not have stands out; an empty one is a pill, not words. */
@Composable
private fun Side(owner: String, fields: List<RecordField>, other: List<RecordField>, tag: String, modifier: Modifier = Modifier) =
    AppCard(modifier.semantics(mergeDescendants = true) {}, tag) {
        Badge(owner)
        fields.forEach { field ->
            val differs = field !in other
            Column {
                AppText(field.label, role = TextRole.Supporting)
                if (field.value == null) {
                    Badge(EMPTY_VALUE, Modifier.padding(top = Spacing.xs), "$tag-empty", quiet = true)
                } else {
                    AppText(
                        field.value,
                        role = if (!differs) TextRole.Body else if (field.isLong) TextRole.Strong else TextRole.Title,
                        color = if (differs) MaterialTheme.colorScheme.onSurface else LocalSupportingColor.current,
                    )
                }
            }
        }
    }
