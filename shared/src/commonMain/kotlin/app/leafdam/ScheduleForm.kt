package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.leafdam.data.Plant
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.CalendarSheet
import app.leafdam.design.DateField
import app.leafdam.design.IntervalPicker
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.ui.IntervalChoices
import app.leafdam.ui.checkSchedule
import app.leafdam.ui.dueLabel
import app.leafdam.ui.nextCareDays
import app.leafdam.ui.nextCareQuickDays
import kotlinx.coroutines.launch

/** What the schedule form starts from: the plant, and the saved schedule's interval and next due date when it has one. */
internal data class ScheduleFormData(val plant: Plant?, val intervalDays: Int?, val nextDueEpochDay: Long?)

/**
 * Sets or changes one schedule of a plant: how often ([choices]) and when next, both picked, never
 * typed. A saved schedule comes filled in, and its next day stays unless the user picks another.
 * [save] stores it; [onSaved] runs after.
 */
@Composable
internal fun ScheduleForm(
    plantId: Long,
    choices: IntervalChoices,
    load: suspend () -> ScheduleFormData,
    save: suspend (intervalDays: Int, nextDueEpochDay: Long) -> Unit,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
    onSaved: () -> Unit,
) {
    val data = produceState<ScheduleFormData?>(null, plantId, choices.label) { value = load() }.value
    if (data?.plant == null) {
        ScreenScaffold("${choices.label} 일정", onBack = navigator::back, loading = data == null) { Gone(PLANT_GONE, navigator) }
    } else {
        LoadedScheduleForm(data, data.plant, choices, save, clock, today, navigator, onSaved)
    }
}

@Composable
private fun LoadedScheduleForm(
    data: ScheduleFormData,
    plant: Plant,
    choices: IntervalChoices,
    save: suspend (intervalDays: Int, nextDueEpochDay: Long) -> Unit,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
    onSaved: () -> Unit,
) {
    val label = choices.label
    val savedDue = data.nextDueEpochDay
    var interval by rememberSaveable { mutableStateOf(data.intervalDays) }
    var nextDue by rememberSaveable { mutableStateOf(savedDue) }
    var intervalError by rememberSaveable { mutableStateOf<String?>(null) }
    var nextDayError by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingDay by rememberSaveable { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    // Taking the last watering back would move the day this form already shows, and saving would undo that.
    LaunchedEffect(Unit) { snackbars.dropUndo() }
    val leave = leaveGuard(interval != data.intervalDays || nextDue != savedDue, saving, navigator::back)

    fun submit() {
        if (saving) return
        // Today at the moment of saving, in the current zone (WD-1): midnight may have passed since the day was picked.
        val result = checkSchedule(interval, nextDue, savedDue, clock.todayEpochDay(), choices.maxDays)
        intervalError = result.intervalError
        nextDayError = result.nextDayError
        val input = result.input ?: return
        saving = true
        scope.launch {
            saveError = messageOf {
                save(input.intervalDays, input.nextDueEpochDay)
                null
            }
            if (saveError == null) {
                snackbars.show("$label 일정을 저장했어요.")
                navigator.back()
                onSaved() // N-2: only after the save, so a permission dialog never holds the schedule back
            } else {
                saving = false
            }
        }
    }

    ScreenScaffold(
        if (savedDue == null) "$label 일정 설정" else "$label 일정 수정",
        onBack = leave,
        bottomBar = { MainActionBar { ActionButton(if (saving) "저장 중" else "저장", "save", it, ButtonStyle.Filled, busy = saving) { submit() } } },
    ) {
        Lead(plant.name, plant.location)
        AppCard {
            AppText("관리 주기", role = TextRole.Title)
            IntervalPicker(choices, interval, nextDue, today.epochDay, intervalError, enabled = !saving) {
                interval = it
                intervalError = null
            }
        }
        AppCard {
            AppText("다음 $label 날짜", role = TextRole.Title)
            val due = nextDue
            DateField(
                "다음 $label 날짜",
                due,
                if (due == null) "오늘부터 고를 수 있어요" else dueLabel(due, today.epochDay),
                today.epochDay,
                "schedule-next-day",
                nextDayError,
                enabled = !saving,
            ) { pickingDay = true }
            if (savedDue != null && due != savedDue) {
                ActionButton("기존 예정일 유지", "schedule-keep-day", enabled = !saving) {
                    nextDue = savedDue
                    nextDayError = null
                }
            }
        }
        saveError?.let { StatusLine(it, "save-error", failed = true) }
    }
    if (pickingDay) {
        CalendarSheet(
            "다음 $label 날짜",
            plant.name,
            nextDue,
            nextCareDays(today.epochDay, choices.maxDays),
            today.epochDay,
            nextCareQuickDays(today.epochDay),
            onApply = {
                nextDue = it
                nextDayError = null
            },
            onDismiss = { pickingDay = false },
        )
    }
}
