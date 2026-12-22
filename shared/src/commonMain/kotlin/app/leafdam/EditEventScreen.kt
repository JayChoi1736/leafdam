package app.leafdam

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.error
import androidx.compose.ui.text.font.FontWeight
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.dueAfterIfKind
import app.leafdam.ui.EventEdit
import app.leafdam.ui.MESSAGE_EDIT_REFUSED
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.editConfirmation
import app.leafdam.ui.editMessage
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.historyLine
import app.leafdam.ui.kindLabel
import kotlin.coroutines.cancellation.CancellationException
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
    navigator: Navigator,
) {
    val data = produceState<EditEventData?>(null, plantId) {
        value = EditEventData(plants.get(plantId), schedules.scheduleFor(plantId), watering.editableEvent(plantId))
    }.value ?: return
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenColumn {
        Title("기록 정정·취소")
        val event = data.event
        val schedule = data.schedule
        if (event == null || schedule == null) {
            BasicText(MESSAGE_EDIT_REFUSED, Modifier.testTag("edit-unavailable"), style = ErrorStyle)
            ActionButton("돌아가기", "dismiss") { navigator.back() }
            return@ScreenColumn
        }
        data.plant?.let { BasicText(it.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold)) }
        BasicText("고칠 기록: ${historyLine(event, today.zone)}", Modifier.testTag("edit-target"), style = BodyStyle)
        BasicText(
            "현재 다음 물주기: ${formatEpochDay(schedule.nextDueEpochDay)}",
            Modifier.testTag("edit-current-due"),
            style = SecondaryStyle,
        )
        val choices = WateringEventKind.entries.filter { it != event.kind }.map { EventEdit.ChangeKind(it) } + EventEdit.Cancel
        val pending = choices.firstOrNull { it.key() == pendingKey }
        if (pending == null) {
            choices.forEach { choice ->
                val label = when (choice) {
                    is EventEdit.ChangeKind -> "${kindLabel(choice.kind)}로 정정"
                    EventEdit.Cancel -> "이 기록 취소"
                }
                ActionButton(label, "choose-${choice.key()}") { pendingKey = choice.key() }
            }
            ActionButton("돌아가기", "dismiss") { navigator.back() }
        } else {
            val newDue = when (pending) {
                is EventEdit.ChangeKind -> event.dueAfterIfKind(pending.kind, schedule.intervalDays)
                EventEdit.Cancel -> event.closedDueEpochDay
            } ?: return@ScreenColumn
            BasicText(
                editConfirmation(event, pending, schedule.nextDueEpochDay, newDue),
                Modifier.testTag("confirm-question"),
                style = BodyStyle,
            )
            error?.let { BasicText(it, Modifier.testTag("edit-error"), style = ErrorStyle) }
            ActionButton("확인", "confirm", enabled = !saving, primary = true) {
                if (saving) return@ActionButton
                saving = true
                scope.launch {
                    try {
                        val now = clock.nowMillis()
                        val result = when (pending) {
                            is EventEdit.ChangeKind -> watering.correct(event.id, pending.kind, now)
                            EventEdit.Cancel -> watering.cancel(event.id, now)
                        }
                        val message = editMessage(result)
                        if (message == null) navigator.back() else error = message
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = MESSAGE_SAVE_FAILED
                    }
                    saving = false
                }
            }
            ActionButton("그만두기", "dismiss") { pendingKey = null }
        }
    }
}

private fun EventEdit.key(): String = when (this) {
    is EventEdit.ChangeKind -> kind.name.lowercase()
    EventEdit.Cancel -> "cancel"
}
