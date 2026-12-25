package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.dueAfterIfKind
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.EmptyState
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.schedule.historyDay
import app.leafdam.ui.EventEdit
import app.leafdam.ui.MARK_CHANGED
import app.leafdam.ui.dayLabel
import app.leafdam.ui.editEffect
import app.leafdam.ui.editMessage
import app.leafdam.ui.editQuestion
import app.leafdam.ui.kindLabel
import kotlinx.coroutines.launch

private data class EditEventData(val plant: Plant?, val schedule: WateringSchedule?, val event: WateringEvent?)

/**
 * Correct or cancel the plant's latest editable event. Nothing is written until the user confirms
 * the question that names the new due date.
 */
@Composable
internal fun EditEventScreen(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
) {
    val data = produceState<EditEventData?>(null, plantId) {
        value = EditEventData(plants.get(plantId), schedules.scheduleFor(plantId), watering.editableEvent(plantId))
    }.value
    var pickedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    LaunchedEffect(Unit) { snackbars.dropUndo() }

    fun ask(edit: EventEdit) {
        error = null
        pendingKey = edit.key()
    }

    ScreenScaffold("물주기 기록", onBack = navigator::back, loading = data == null) {
        if (data == null) return@ScreenScaffold
        val event = data.event
        val schedule = data.schedule
        if (event == null || schedule == null) {
            EmptyState(
                "이 기록은 바꿀 수 없어요",
                "최근 기록만 바꿀 수 있어요. 기록한 뒤에 일정을 바꿨다면 정정하거나 취소할 수 없어요.",
                "edit-unavailable",
                Res.drawable.leafdam_scene_problem,
            ) { ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back) }
            return@ScreenScaffold
        }
        val recordedOn = dayLabel(event.historyDay(today.zone).epochDay, today.epochDay)
        Lead("물주기 기록 변경", listOfNotNull(data.plant?.name, recordedOn).joinToString(" · "))
        AppCard {
            AppText("현재 기록", role = TextRole.Title)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Badge(kindLabel(event.kind), tag = "edit-target")
                if (event.correctedAtEpochMillis != null) Badge(MARK_CHANGED)
            }
            AppText(
                "다음 물주기는 ${dayLabel(schedule.nextDueEpochDay, today.epochDay)}",
                Modifier.tagged("edit-current-due"),
                TextRole.Supporting,
            )
        }
        val changes = WateringEventKind.entries.filter { it != event.kind }.map { EventEdit.ChangeKind(it) }
        val picked = changes.firstOrNull { it.key() == pickedKey } ?: changes.first()
        AppCard {
            AppText("어떻게 바꿀까요?", role = TextRole.Title)
            ChoiceChips(changes.map { Choice(it, kindLabel(it.kind), "choose-${it.key()}") }, picked) { pickedKey = it.key() }
            ActionButton("기록 변경", "change-event", Modifier.fillMaxWidth(), ButtonStyle.Filled) { ask(picked) }
            ActionButton("이 기록 취소", "choose-cancel", Modifier.fillMaxWidth()) { ask(EventEdit.Cancel) }
        }
        val pending = (changes + EventEdit.Cancel).firstOrNull { it.key() == pendingKey } ?: return@ScreenScaffold
        val newDue = when (pending) {
            is EventEdit.ChangeKind -> event.dueAfterIfKind(pending.kind, schedule.intervalDays)
            EventEdit.Cancel -> event.closedDueEpochDay
        } ?: return@ScreenScaffold
        val confirmText = when (pending) {
            is EventEdit.ChangeKind -> "${kindLabel(pending.kind)}로 변경"
            EventEdit.Cancel -> "${kindLabel(event.kind)} 취소"
        }
        ConfirmDialog(
            editQuestion(event.kind, pending),
            editEffect(pending, schedule.nextDueEpochDay, newDue, today),
            destructive = pending == EventEdit.Cancel, // another kind can be changed back
            confirm = DialogAction(confirmText, "confirm") {
                if (saving) return@DialogAction
                saving = true
                error = null
                scope.launch {
                    val problem = messageOf {
                        val now = clock.nowMillis()
                        editMessage(
                            when (pending) {
                                is EventEdit.ChangeKind -> watering.correct(event.id, pending.kind, now)
                                EventEdit.Cancel -> watering.cancel(event.id, now)
                            },
                        )
                    }
                    if (problem == null) {
                        pendingKey = null
                        snackbars.show(if (pending == EventEdit.Cancel) "물주기 기록을 취소했어요." else "물주기 기록을 변경했어요.")
                        navigator.back()
                    } else {
                        error = problem.text
                    }
                    saving = false
                }
            },
            dismiss = DialogAction("기록 유지", "dismiss") { pendingKey = null },
            textTag = "confirm-question",
            busy = saving,
            problem = error,
            problemTag = "edit-error",
        )
    }
}

private fun EventEdit.key(): String = when (this) {
    is EventEdit.ChangeKind -> kind.name.lowercase()
    EventEdit.Cancel -> "cancel"
}
