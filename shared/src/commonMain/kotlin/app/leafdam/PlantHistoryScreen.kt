package app.leafdam

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareType
import app.leafdam.data.DeleteRepeatResult
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.EmptyState
import app.leafdam.design.Lead
import app.leafdam.design.ListScaffold
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.Motion
import app.leafdam.design.PlaceholderBar
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_add
import app.leafdam.ui.HistoryEntry
import app.leafdam.ui.MARK_CANCELED
import app.leafdam.ui.MARK_CHANGED
import app.leafdam.ui.MESSAGE_NOT_A_REPEAT
import app.leafdam.ui.MESSAGE_REPEAT_WAITS_FOR_CONFLICT
import app.leafdam.ui.NOTE_DAY_NOT_FIXED
import app.leafdam.ui.RecordKind
import app.leafdam.ui.canceledNote
import app.leafdam.ui.canceledTitle
import app.leafdam.ui.careCancelQuestion
import app.leafdam.ui.careLabel
import app.leafdam.ui.careSameDayDeleteQuestion
import app.leafdam.ui.careSameDayNotice
import app.leafdam.ui.careTitle
import app.leafdam.ui.dayLabel
import app.leafdam.ui.editMessage
import app.leafdam.ui.historyOf
import app.leafdam.ui.monthLabel
import app.leafdam.ui.monthOf
import app.leafdam.ui.recordKind
import app.leafdam.ui.sameDayDeleteQuestion
import app.leafdam.ui.sameDayNotice
import app.leafdam.ui.wateringTitle
import kotlinx.coroutines.launch

private class HistoryData(
    val plant: Plant?,
    val waterings: List<WateringEvent>,
    val care: List<CareCompletion>,
    val growth: List<GrowthRecord>,
    /** The kinds of care the plant has a schedule for. */
    val planned: Set<RecordKind>,
    val sameDay: List<SameDayCompletions>,
    val careSameDay: List<CareSameDay>,
    val editable: WateringEvent?,
    val cancelable: Map<CareType, CareCompletion>,
    /** The next day of each cancelable completion's schedule. */
    val careDue: Map<CareType, Long>,
)

private enum class Question { DELETE_WATERING_REPEAT, DELETE_CARE_REPEAT, CANCEL_CARE }

/** Everything recorded about a plant, newest first, and next to each record what can still be changed about it. [initialKind] null shows all kinds; [onlyHere]: no account has the plant. */
@Composable
internal fun PlantHistoryScreen(
    plantId: Long,
    initialKind: RecordKind?,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
    sync: SyncStatuses,
    unsent: UnsentChanges,
    clock: AppClock,
    onlyHere: Boolean,
) {
    var reload by remember { mutableIntStateOf(0) }
    val data = produceState<HistoryData?>(null, plantId, refreshKey, reload) {
        val careSchedules = CareType.entries.mapNotNull { care.scheduleFor(plantId, it) }
        value = HistoryData(
            plants.get(plantId),
            watering.historyFor(plantId).asReversed(),
            care.historyFor(plantId).asReversed(),
            growth.recordsFor(plantId),
            careSchedules.mapTo(mutableSetOf()) { it.type.recordKind }.apply { if (schedules.scheduleFor(plantId) != null) add(RecordKind.WATERING) },
            watering.sameDayCompletionsFor(plantId),
            care.sameDayFor(plantId),
            watering.editableEvent(plantId),
            CareType.entries.mapNotNull { type -> care.cancelable(plantId, type)?.let { type to it } }.toMap(),
            careSchedules.associate { it.type to it.nextDueEpochDay },
        )
    }.value
    var kind by rememberSaveable { mutableStateOf(initialKind) }
    var question by rememberSaveable { mutableStateOf<Question?>(null) }
    var questionId by rememberSaveable { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<Answer?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    fun ask(about: Question, id: String) {
        question = about
        questionId = id
        refused = null
    }

    /** Runs what the open question was about; [change] answers why nothing changed, or null. */
    fun confirm(done: String, change: suspend () -> String?) {
        if (question == null || busy) return
        busy = true
        scope.launch {
            refused = messageOf(change)
            question = null
            busy = false
            if (refused == null) snackbars.show(done)
            reload++
        }
    }

    ListScaffold(
        "전체 기록",
        onBack = navigator::back,
        loading = data == null,
        pinned = refused?.let { { AnswerNotice(it, "history-message") } },
        placeholders = { HistoryPlaceholders() },
    ) {
        if (data == null) return@ListScaffold
        val plant = data.plant
        if (plant == null) {
            item { Gone(PLANT_GONE, navigator) }
            return@ListScaffold
        }
        val entries = historyOf(data.waterings, data.care, data.growth, today.zone)
        val write = { navigator.open(Screen.EditGrowth(plantId, null)) }
        if (entries.isEmpty()) {
            item(key = "empty") {
                EmptyState("아직 기록이 없어요.", "돌봄을 완료하거나 성장 기록을 남기면 여기에 보여요.", "history-empty") {
                    ActionButton("성장 기록 쓰기", "add-growth", it, ButtonStyle.Filled, Res.drawable.leafdam_ic_add, onClick = write)
                }
            }
            return@ListScaffold
        }
        item(key = "lead") { Lead("${plant.name}의 기록", "돌봄과 성장을 날짜순으로 봐요.", titleTag = "history-title") }
        item(key = "kinds") { KindChips(kind) { kind = it } }
        val shown = entries.filter { kind == null || it.kind == kind }
        if (shown.isEmpty()) {
            item(key = "none-of-kind") {
                NoneOfKind(checkNotNull(kind), kind in data.planned, onWrite = write) { navigator.open(scheduleScreen(plantId, it)) }
            }
        }
        val cards = GrowthCards(plant, photos, refreshKey, today, sync, unsent, navigator)
        shown.groupBy { monthOf(it.epochDay) }.forEach { (month, records) ->
            item(key = "month-$month") { Box(settling()) { SectionHead(monthLabel(month, today.epochDay)) } }
            items(records, key = ::keyOf) { entry ->
                when (entry) {
                    is HistoryEntry.Growth -> GrowthCard(cards, entry.record, entry.index, large = true, settling())
                    is HistoryEntry.Watering -> WateringCard(entry, data, today, sync, busy, settling(), onChange = { navigator.open(Screen.EditEvent(plantId)) }) {
                        ask(Question.DELETE_WATERING_REPEAT, it)
                    }
                    is HistoryEntry.Care -> CareRecordCard(entry, data, today, sync, busy, settling(), onCancel = { ask(Question.CANCEL_CARE, it) }) {
                        ask(Question.DELETE_CARE_REPEAT, it)
                    }
                }
            }
        }
    }

    val plant = data?.plant ?: return
    val dismiss = { question = null }
    when (question) {
        null -> Unit
        Question.DELETE_WATERING_REPEAT -> data.sameDay.firstOrNull { it.repeat.id == questionId }?.let { day ->
            ConfirmDialog(
                "${plant.name}의 중복 물주기 기록을 지울까요?",
                sameDayDeleteQuestion(day, today, onlyHere),
                DialogAction("한 건 지우기", "confirm-delete-repeat") {
                    confirm("중복 기록 1건을 지웠어요.") { repeatMessage(watering.deleteRepeat(day.repeat.id)) }
                },
                DialogAction("기록 남기기", "dismiss-delete-repeat", dismiss),
                textTag = "delete-repeat-question",
                busy = busy,
            )
        }
        Question.DELETE_CARE_REPEAT -> data.careSameDay.firstOrNull { it.repeat.id == questionId }?.let { day ->
            ConfirmDialog(
                "${plant.name}의 중복 ${careLabel(day.type)} 기록을 지울까요?",
                careSameDayDeleteQuestion(day, today, onlyHere),
                DialogAction("한 건 지우기", "confirm-care-delete-repeat") {
                    confirm("중복 기록 1건을 지웠어요.") { repeatMessage(care.deleteRepeat(day.repeat.id)) }
                },
                DialogAction("기록 남기기", "dismiss-care-delete-repeat", dismiss),
                textTag = "care-delete-repeat-question",
                busy = busy,
            )
        }
        Question.CANCEL_CARE -> data.cancelable.entries.firstOrNull { it.value.id == questionId }?.let { (type, completion) ->
            val currentDue = data.careDue[type] ?: return@let
            ConfirmDialog(
                "${plant.name}의 ${careLabel(type)} 기록을 취소할까요?",
                careCancelQuestion(completion, currentDue, today),
                DialogAction("기록 취소하기", "confirm-care-cancel") {
                    confirm("${careLabel(type)} 기록을 취소했어요.") { editMessage(care.cancel(completion.id, clock.nowMillis())) }
                },
                DialogAction("기록 유지", "dismiss-care-cancel", dismiss),
                textTag = "care-cancel-question",
                busy = busy,
            )
        }
    }
}

private fun repeatMessage(result: DeleteRepeatResult): String? = when (result) {
    DeleteRepeatResult.DELETED -> null
    DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
    DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
}

private fun keyOf(entry: HistoryEntry): String = when (entry) {
    is HistoryEntry.Watering -> "watering-${entry.event.id}"
    is HistoryEntry.Care -> "care-${entry.completion.id}"
    is HistoryEntry.Growth -> "growth-${entry.record.id}"
}

@Composable
private fun LazyItemScope.settling(): Modifier = Modifier.animateItem(tween(Motion.CONTENT), tween(Motion.CONTENT), tween(Motion.CONTENT))

@Composable
private fun KindChips(picked: RecordKind?, onPick: (RecordKind?) -> Unit) {
    // ChoiceChips takes null for "nothing picked", and here null is 전체.
    val all = "all"
    val choices = listOf(Choice(all, "전체", "history-kind-all")) + RecordKind.entries.map { Choice(it.name, it.label, "history-kind-${it.name.lowercase()}") }
    ChoiceChips(choices, picked?.name ?: all) { name -> onPick(RecordKind.entries.firstOrNull { it.name == name }) }
}

@Composable
private fun NoneOfKind(kind: RecordKind, planned: Boolean, onWrite: () -> Unit, onSchedule: (RecordKind) -> Unit) {
    val action: (@Composable (Modifier) -> Unit)? = when {
        kind == RecordKind.GROWTH -> { modifier -> ActionButton("성장 기록 쓰기", "add-growth", modifier, ButtonStyle.Filled, Res.drawable.leafdam_ic_add, onClick = onWrite) }
        !planned -> { modifier -> ActionButton("${kind.label} 일정 만들기", "history-schedule", modifier, ButtonStyle.Filled) { onSchedule(kind) } }
        else -> null
    }
    val hint = when {
        kind == RecordKind.GROWTH -> "사진이나 메모로 오늘의 식물을 기록해 보세요."
        planned -> "돌볼 날에 오늘 탭에서 완료하면 여기에 남아요."
        else -> "일정을 만들면 오늘 탭에서 완료하고 여기에 남길 수 있어요."
    }
    EmptyState("이 종류의 기록이 아직 없어요.", hint, "history-none-of-kind", action = action)
}

@Composable
private fun WateringCard(
    entry: HistoryEntry.Watering,
    data: HistoryData,
    today: Today,
    sync: SyncStatuses,
    busy: Boolean,
    modifier: Modifier,
    onChange: () -> Unit,
    onDeleteRepeat: (String) -> Unit,
) {
    val event = entry.event
    val editable = data.editable?.id == event.id
    val repeat = data.sameDay.withIndex().firstOrNull { it.value.repeat.id == event.id }
    CareEntryCard(
        entry.kind, wateringTitle(event.kind), entry.epochDay, today, "history-${entry.index}", sync.event(event.id), "sync-history-${entry.index}", modifier,
        changed = event.correctedAtEpochMillis != null,
        canceled = event.isCanceled,
        note = if (entry.dayIsFixed) null else NOTE_DAY_NOT_FIXED,
        nextDue = event.dueAfterEpochDay.takeIf { editable },
    ) {
        if (repeat != null) {
            RepeatedDay(sameDayNotice(repeat.value, today), "same-day-${repeat.index}", "delete-repeat-${repeat.index}", !busy) { onDeleteRepeat(event.id) }
        }
        if (editable) ActionButton("물주기 기록 바꾸기", "edit-event", enabled = !busy, onClick = onChange)
    }
}

@Composable
private fun CareRecordCard(
    entry: HistoryEntry.Care,
    data: HistoryData,
    today: Today,
    sync: SyncStatuses,
    busy: Boolean,
    modifier: Modifier,
    onCancel: (String) -> Unit,
    onDeleteRepeat: (String) -> Unit,
) {
    val completion = entry.completion
    val cancelable = data.cancelable[completion.type]?.id == completion.id
    val repeat = data.careSameDay.withIndex().firstOrNull { it.value.repeat.id == completion.id }
    CareEntryCard(
        entry.kind, careTitle(completion.type), entry.epochDay, today, "care-history-${entry.index}",
        sync.careCompletion(completion.id), "sync-care-history-${entry.index}", modifier,
        canceled = completion.isCanceled,
        nextDue = completion.dueAfterEpochDay.takeIf { cancelable },
    ) {
        if (repeat != null) {
            RepeatedDay(careSameDayNotice(repeat.value, today), "care-same-day-${repeat.index}", "care-delete-repeat-${repeat.index}", !busy) { onDeleteRepeat(completion.id) }
        }
        if (cancelable) {
            ActionButton("${careLabel(completion.type)} 기록 취소", "cancel-care-${completion.type.stored}", enabled = !busy) { onCancel(completion.id) }
        }
    }
}

/** One finished care: what, when, what became of the record, and the [actions] it still allows. A canceled one has no green, so it is not taken for done. */
@Composable
private fun CareEntryCard(
    kind: RecordKind,
    title: String,
    epochDay: Long,
    today: Today,
    tag: String,
    syncState: SyncState?,
    syncTag: String,
    modifier: Modifier,
    changed: Boolean = false,
    canceled: Boolean = false,
    note: String? = null,
    nextDue: Long? = null,
    actions: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AppCard(modifier) {
        Row(Modifier.fillMaxWidth().tagged(tag).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(Spacing.md)) {
            Box(Modifier.size(48.dp).clip(CircleShape).background(if (canceled) colors.surfaceContainerHighest else colors.primaryContainer), Alignment.Center) {
                AppIcon(recordIcon(kind), tint = if (canceled) colors.onSurfaceVariant else colors.onPrimaryContainer)
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.xs)) {
                AppText(dayLabel(epochDay, today.epochDay), role = TextRole.Supporting)
                AppText(if (canceled) canceledTitle(kind) else title, role = TextRole.Title, color = if (canceled) colors.onSurfaceVariant else colors.onSurface)
                if (canceled) AppText(canceledNote(title), role = TextRole.Supporting)
                if (note != null) AppText(note, role = TextRole.Supporting)
                if (nextDue != null) AppText("다음 ${kind.label}는 ${dayLabel(nextDue, today.epochDay)}", role = TextRole.Supporting)
                if (changed || canceled) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        if (changed) Badge(MARK_CHANGED, quiet = canceled)
                        if (canceled) Badge(MARK_CANCELED, quiet = true)
                    }
                }
            }
        }
        SyncLine(syncState, syncTag)
        actions()
    }
}

/** CF-4: a day with more than one completion, and the way to delete one of them. */
@Composable
private fun RepeatedDay(text: String, tag: String, deleteTag: String, enabled: Boolean, onDelete: () -> Unit) {
    AppText(text, Modifier.tagged(tag), TextRole.Strong)
    ActionButton("하나 지우기", deleteTag, style = ButtonStyle.Destructive, enabled = enabled, onClick = onDelete)
}

@Composable
private fun HistoryPlaceholders() {
    PlaceholderBar(0.6f, 34.dp)
    PlaceholderBar(1f, 48.dp)
    repeat(4) {
        AppCard {
            PlaceholderBar(0.3f, 14.dp)
            PlaceholderBar(0.5f, 20.dp)
        }
    }
}
