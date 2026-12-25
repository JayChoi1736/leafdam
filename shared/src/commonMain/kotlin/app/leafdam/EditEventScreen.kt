package app.leafdam

import androidx.compose.foundation.layout.PaddingValues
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
import app.leafdam.design.ButtonStyle
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.Hairline
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MenuRow
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_calendar
import app.leafdam.resources.leafdam_ic_check
import app.leafdam.resources.leafdam_ic_close
import app.leafdam.resources.leafdam_ic_next
import app.leafdam.ui.EventEdit
import app.leafdam.ui.MESSAGE_EDIT_REFUSED
import app.leafdam.ui.editConfirmation
import app.leafdam.ui.editMessage
import app.leafdam.ui.historyLine
import app.leafdam.ui.kindLabel
import app.leafdam.ui.nextDueText
import kotlinx.coroutines.launch

private data class EditEventData(val plant: Plant?, val schedule: WateringSchedule?, val event: WateringEvent?)

/**
 * Correct or cancel the plant's latest editable event. Nothing is written until the user picks
 * a change and then confirms the question that names the new due date.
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
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    LaunchedEffect(Unit) { snackbars.dropUndo() }
    ScreenScaffold("기록 정정·취소", onBack = navigator::back, loading = data == null) {
        if (data == null) return@ScreenScaffold
        val event = data.event
        val schedule = data.schedule
        if (event == null || schedule == null) {
            StatusLine(MESSAGE_EDIT_REFUSED, "edit-unavailable", failed = true)
            ActionButton("돌아가기", "dismiss", Modifier.fillMaxWidth(), ButtonStyle.Filled, onClick = navigator::back)
            return@ScreenScaffold
        }
        data.plant?.let { Lead(it.name) }
        AppCard {
            AppText("고칠 기록", role = TextRole.Supporting)
            AppText(historyLine(event, today), Modifier.tagged("edit-target"), TextRole.Title)
            AppText(nextDueText("물주기", schedule.nextDueEpochDay, today.epochDay), Modifier.tagged("edit-current-due"), TextRole.Supporting)
        }
        SectionHead("어떻게 고칠까요?")
        val choices = WateringEventKind.entries.filter { it != event.kind }.map { EventEdit.ChangeKind(it) } + EventEdit.Cancel
        AppCard(padding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.xs)) {
            choices.forEachIndexed { index, choice ->
                if (index > 0) Hairline()
                val (icon, label) = when (choice) {
                    is EventEdit.ChangeKind -> kindIcon(choice.kind) to "${kindLabel(choice.kind)}로 정정"
                    EventEdit.Cancel -> Res.drawable.leafdam_ic_close to "이 기록 취소"
                }
                MenuRow(icon, label, "choose-${choice.key()}") {
                    error = null
                    pendingKey = choice.key()
                }
            }
        }
        val pending = choices.firstOrNull { it.key() == pendingKey } ?: return@ScreenScaffold
        val newDue = when (pending) {
            is EventEdit.ChangeKind -> event.dueAfterIfKind(pending.kind, schedule.intervalDays)
            EventEdit.Cancel -> event.closedDueEpochDay
        } ?: return@ScreenScaffold
        val cancels = pending == EventEdit.Cancel
        ConfirmDialog(
            if (cancels) "물주기 기록 취소" else "물주기 기록 정정",
            editConfirmation(event, pending, schedule.nextDueEpochDay, newDue, today),
            DialogAction(if (cancels) "기록 취소하기" else "정정하기", "confirm") {
                if (saving) return@DialogAction
                saving = true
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
                        snackbars.show(if (cancels) "물주기 기록을 취소했어요." else "물주기 기록을 정정했어요.")
                        navigator.back()
                    } else {
                        error = problem.text
                    }
                    saving = false
                }
            },
            DialogAction("그만두기", "dismiss") { pendingKey = null },
            textTag = "confirm-question",
            destructive = false,
            busy = saving,
            problem = error,
            problemTag = "edit-error",
        )
    }
}

private fun kindIcon(kind: WateringEventKind) = when (kind) {
    WateringEventKind.COMPLETED -> Res.drawable.leafdam_ic_check
    WateringEventKind.SNOOZED -> Res.drawable.leafdam_ic_calendar
    WateringEventKind.SKIPPED -> Res.drawable.leafdam_ic_next
}

private fun EventEdit.key(): String = when (this) {
    is EventEdit.ChangeKind -> kind.name.lowercase()
    EventEdit.Cancel -> "cancel"
}
