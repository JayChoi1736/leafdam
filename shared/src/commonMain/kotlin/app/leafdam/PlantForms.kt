package app.leafdam

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import app.leafdam.data.Plant
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.PlantInput
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.parsePlantInput
import app.leafdam.ui.parseScheduleInput
import app.leafdam.ui.relativeDueLabel
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PlantForm(title: String, initial: Plant?, onSave: suspend (PlantInput.Valid) -> Unit, navigator: Navigator) {
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var location by rememberSaveable { mutableStateOf(initial?.location ?: "") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenColumn {
        Title(title)
        LabeledField("식물 이름 (필수)", name, "plant-name", nameError) {
            name = it
            nameError = null
        }
        LabeledField("장소 (선택, 예: 거실 창가)", location, "plant-location", null) { location = it }
        saveError?.let { BasicText(it, style = ErrorStyle) }
        ActionButton("저장", "save", enabled = !saving, primary = true) {
            if (saving) return@ActionButton // a second tap before recomposition must not add a second plant
            when (val input = parsePlantInput(name, location)) {
                PlantInput.BlankName -> nameError = ERROR_BLANK_NAME
                is PlantInput.Valid -> {
                    saving = true
                    scope.launch {
                        try {
                            onSave(input)
                            navigator.back()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            saveError = "저장하지 못했어요. 다시 시도해 주세요."
                            saving = false
                        }
                    }
                }
            }
        }
        ActionButton("취소", "cancel") { navigator.back() }
    }
}

/** What the schedule form starts from: the plant, and the saved schedule's interval and next due date when it has one. */
internal data class ScheduleFormData(val plant: Plant?, val intervalDays: Int?, val nextDueEpochDay: Long?)

/**
 * Sets or changes one schedule of a plant: watering, fertilizing or repotting ([label]), with an
 * interval of 1..[maxDays] days and the days until the next one. [save] stores it; [onSaved] runs after.
 */
@Composable
internal fun ScheduleForm(
    plantId: Long,
    label: String,
    maxDays: Int,
    load: suspend () -> ScheduleFormData,
    save: suspend (intervalDays: Int, nextDueEpochDay: Long) -> Unit,
    clock: AppClock,
    today: Today,
    navigator: Navigator,
    onSaved: () -> Unit,
) {
    val data = produceState<ScheduleFormData?>(null, plantId, label) { value = load() }.value ?: return
    val existingDue = data.nextDueEpochDay
    var interval by rememberSaveable { mutableStateOf(data.intervalDays?.toString() ?: "") }
    var nextIn by rememberSaveable { mutableStateOf("") }
    var intervalError by rememberSaveable { mutableStateOf<String?>(null) }
    var nextInError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenColumn {
        Title(if (existingDue == null) "$label 일정 설정" else "$label 일정 수정")
        data.plant?.let { BasicText(it.name, style = BodyStyle) }
        LabeledField("$label 주기 (며칠마다)", interval, "schedule-interval", intervalError, KeyboardType.Number) {
            interval = it
            intervalError = null
        }
        LabeledField(
            if (existingDue == null) "다음 ${label}까지 남은 날 (0 = 오늘)" else "다음 ${label}까지 남은 날 (0 = 오늘, 비우면 유지)",
            nextIn,
            "schedule-next-in",
            nextInError,
            KeyboardType.Number,
        ) {
            nextIn = it
            nextInError = null
        }
        if (existingDue != null) {
            BasicText(
                "현재 다음 $label: ${formatEpochDay(existingDue)} (${relativeDueLabel(existingDue, today.epochDay)})",
                Modifier.testTag("schedule-current"),
                style = SecondaryStyle,
            )
        }
        saveError?.let { BasicText(it, style = ErrorStyle) }
        ActionButton("저장", "save", enabled = !saving, primary = true) {
            if (saving) return@ActionButton
            val result = parseScheduleInput(interval, nextIn, hasSchedule = existingDue != null, maxDays = maxDays, label = label)
            intervalError = result.intervalError
            nextInError = result.nextInError
            val input = result.input ?: return@ActionButton
            saving = true
            scope.launch {
                try {
                    // Today at the moment of saving, in the current zone (WD-1), plus whole calendar days (WR-1).
                    val nextDue = input.daysUntilNext?.let { clock.todayEpochDay() + it } ?: existingDue!!
                    save(input.intervalDays, nextDue)
                    navigator.back()
                    onSaved() // N-2: only after the save, so a permission dialog never holds the schedule back
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    saveError = "저장하지 못했어요. 다시 시도해 주세요."
                    saving = false
                }
            }
        }
        ActionButton("취소", "cancel") { navigator.back() }
    }
}
