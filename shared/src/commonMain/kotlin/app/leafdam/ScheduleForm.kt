package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.data.Plant
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.BottomSheet
import app.leafdam.design.ButtonStyle
import app.leafdam.design.CalendarSheet
import app.leafdam.design.CloseSheet
import app.leafdam.design.DateField
import app.leafdam.design.IntervalPicker
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.TextRole
import app.leafdam.design.scrolledTo
import app.leafdam.ui.IntervalChoices
import app.leafdam.ui.ScheduleInput
import app.leafdam.ui.checkSchedule
import app.leafdam.ui.dueLabel
import app.leafdam.ui.nextCareDays
import app.leafdam.ui.nextCareQuickDays
import kotlinx.coroutines.launch

/** What the schedule form starts from: the plant, and the saved schedule's interval and next due date when it has one. */
internal data class ScheduleFormData(val plant: Plant?, val intervalDays: Int?, val nextDueEpochDay: Long?)

/**
 * Sets or changes one schedule of a plant in a sheet over the plant: how often ([choices]) and when
 * next, both picked, never typed. [save] stores it; [onSaved] runs once the sheet is gone.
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
    val data = produceState<ScheduleFormData?>(null, plantId, choices.label) { value = load() }.value ?: return
    if (data.plant == null) {
        BottomSheet("${choices.label} 일정", "schedule", navigator::back) { Gone(PLANT_GONE, navigator) }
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
    val draft = rememberSaveable(saver = ScheduleDraft.Saver) { ScheduleDraft(data.intervalDays, data.nextDueEpochDay) }
    var saveError by remember { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    LaunchedEffect(Unit) { snackbars.dropUndo() }

    fun submit(close: CloseSheet) {
        if (saving) return
        // Today at the moment of saving, in the current zone (WD-1): midnight may have passed since the day was picked.
        val input = draft.check(clock.todayEpochDay(), choices.maxDays) ?: return
        saving = true
        saveError = null
        scope.launch {
            saveError = messageOf {
                save(input.intervalDays, input.nextDueEpochDay)
                null
            }
            if (saveError == null) {
                saved = true
                close { snackbars.show("$label 일정을 저장했어요.") }
            } else {
                saving = false
            }
        }
    }

    BottomSheet(
        if (data.nextDueEpochDay == null) "$label 일정 설정" else "$label 일정 편집",
        "schedule",
        onDismiss = {
            navigator.back()
            if (saved) onSaved() // N-2: only after the save, so a permission dialog never holds the schedule back
        },
        supporting = plant.name,
        changed = draft.changed,
        busy = saving,
        footer = { close ->
            ActionButton(if (saving) "저장 중" else "일정 저장", "save", Modifier.fillMaxWidth(), ButtonStyle.Filled, busy = saving) { submit(close) }
        },
    ) {
        ScheduleFields(draft, choices, today, enabled = !saving)
        saveError?.let { AnswerNotice(it, "save-error") }
    }
}

/**
 * The interval and the next day a form is about to save. What the plant has now comes filled in, and
 * its next day stays unless the user picks another.
 */
@Stable
internal class ScheduleDraft(
    private val savedInterval: Int?,
    private val savedDue: Long?,
    interval: Int? = savedInterval,
    nextDue: Long? = savedDue,
    intervalError: String? = null,
    nextDayError: String? = null,
) {
    var interval by mutableStateOf(interval)
        private set
    var nextDue by mutableStateOf(nextDue)
        private set
    var intervalError by mutableStateOf(intervalError)
        private set
    var nextDayError by mutableStateOf(nextDayError)
        private set

    /** Counts the tries to save, so that the same error answers each of them. */
    var checks by mutableIntStateOf(0)
        private set

    val changed: Boolean get() = interval != savedInterval || nextDue != savedDue

    /** The day the plant has now, once another is picked. */
    val replacedDue: Long? get() = savedDue?.takeIf { it != nextDue }

    fun pickInterval(days: Int) {
        interval = days
        intervalError = null
    }

    fun pickDay(epochDay: Long) {
        nextDue = epochDay
        nextDayError = null
    }

    /** What to save, or null after saying under the fields what is missing. */
    fun check(todayEpochDay: Long, maxDays: Int): ScheduleInput? {
        val result = checkSchedule(interval, nextDue, savedDue, todayEpochDay, maxDays)
        intervalError = result.intervalError
        nextDayError = result.nextDayError
        checks++
        return result.input
    }

    companion object {
        val Saver = listSaver<ScheduleDraft, Any?>(
            save = { listOf(it.savedInterval, it.savedDue, it.interval, it.nextDue, it.intervalError, it.nextDayError) },
            restore = { saved ->
                ScheduleDraft(saved[0] as Int?, saved[1] as Long?, saved[2] as Int?, saved[3] as Long?, saved[4] as String?, saved[5] as String?)
            },
        )
    }
}

/** The two choices of a schedule, each in its card. The first one that is wrong scrolls into view. */
@Composable
internal fun ScheduleFields(draft: ScheduleDraft, choices: IntervalChoices, today: Today, enabled: Boolean) {
    var pickingDay by rememberSaveable { mutableStateOf(false) }
    AppCard(Modifier.scrolledTo(draft.intervalError?.let { draft.checks })) {
        AppText("관리 주기", role = TextRole.Title)
        IntervalPicker(choices, draft.interval, draft.nextDue, today.epochDay, draft.intervalError, enabled, draft::pickInterval)
    }
    AppCard(Modifier.scrolledTo(draft.nextDayError?.let { draft.checks }.takeIf { draft.intervalError == null })) {
        AppText(NEXT_DAY, role = TextRole.Title)
        val due = draft.nextDue
        DateField(
            "다음 ${choices.label} 날짜",
            due,
            if (due == null) "오늘부터 고를 수 있어요" else dueLabel(due, today.epochDay),
            today.epochDay,
            "schedule-next-day",
            draft.nextDayError,
            enabled,
        ) { pickingDay = true }
        draft.replacedDue?.let { ActionButton("기존 예정일 유지", "schedule-keep-day", enabled = enabled) { draft.pickDay(it) } }
    }
    if (pickingDay) {
        CalendarSheet(
            NEXT_DAY,
            choices.label,
            draft.nextDue,
            nextCareDays(today.epochDay, choices.maxDays),
            today.epochDay,
            nextCareQuickDays(today.epochDay),
            onApply = draft::pickDay,
            onDismiss = { pickingDay = false },
        )
    }
}

private const val NEXT_DAY = "다음 돌봄 날짜"
