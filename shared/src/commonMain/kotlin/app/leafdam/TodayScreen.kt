package app.leafdam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CloseResult
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonGroup
import app.leafdam.design.ButtonStyle
import app.leafdam.design.EmptyState
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.Notice
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.Undo
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_bell
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_empty
import app.leafdam.schedule.CareTask
import app.leafdam.schedule.TodayTask
import app.leafdam.schedule.todayCareTasks
import app.leafdam.schedule.todayTasks
import app.leafdam.ui.careCloseMessage
import app.leafdam.ui.careLabel
import app.leafdam.ui.closeMessage
import app.leafdam.ui.dateText
import app.leafdam.ui.dayLabel
import app.leafdam.ui.dueLabel
import app.leafdam.ui.kindLabel
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class TodayData(
    val plants: List<Plant>,
    val schedules: List<WateringSchedule>,
    val careSchedules: List<CareSchedule>,
    val covers: Map<Long, String>,
)

private class Outcome(val message: String, val undo: Undo?)

/**
 * What is due today or overdue, each with its buttons, under anything about the account or the
 * reminders that needs the user. Every tap answers with a message; a record it wrote can be taken
 * back from there by the rules of the detail screen, which keep it in the history as canceled.
 * [onChanged] makes the app's screens read again.
 */
@Composable
internal fun TodayScreen(
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
    notifications: NotificationUi,
    accounts: Accounts?,
    forgetDeleted: suspend (String) -> Boolean,
    onChanged: () -> Unit,
) {
    var saving by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    val accountState = accounts?.state?.collectAsState()?.value
    suspend fun load() = TodayData(plants.getAll(), schedules.getAll(), care.schedules(), growth.covers())
    var loaded by remember { mutableStateOf<TodayData?>(null) }
    LaunchedEffect(refreshKey) { loaded = load() }
    val data = loaded

    /** Runs the change behind button [tag]. Until the list stands still again every other tap is dropped. */
    fun act(tag: String, change: suspend () -> Outcome) {
        if (saving != null) return
        saving = tag
        scope.launch {
            val failed = messageOf {
                val outcome = change()
                snackbars.show(outcome.message, outcome.undo)
                null
            }
            if (failed != null) snackbars.show(failed.text)
            onChanged()
            loaded = load()
            delay(SETTLE_MILLIS)
            saving = null
        }
    }

    fun close(tag: String, task: TodayTask, kind: WateringEventKind) = act(tag) {
        val now = clock.nowMillis()
        val id = "w-${task.plant.id}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
        val result = watering.close(task.plant.id, task.schedule.nextDueEpochDay, kind, id, now, clock.zone())
        val undo = (result as? CloseResult.Closed)?.event?.let { Undo(Undo.Kind.WATERING, it.id) }
        Outcome(closeMessage(task.plant.name, result, today), undo)
    }

    fun complete(tag: String, task: CareTask) = act(tag) {
        val now = clock.nowMillis()
        val type = task.schedule.type
        val id = "c-${task.plant.id}-${type.stored}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
        val result = care.complete(task.plant.id, type, task.schedule.nextDueEpochDay, id, now, clock.zone())
        val undo = if (result is CareCloseResult.Closed) Undo(Undo.Kind.CARE, id) else null
        Outcome(careCloseMessage(task.plant.name, type, result, today), undo)
    }

    ScreenScaffold("오늘", loading = data == null) {
        if (data == null) return@ScreenScaffold
        // WD-7: recomputed from the loaded rows as soon as today changes, with no reload.
        val tasks = todayTasks(data.plants, data.schedules, today.epochDay)
        val careTasks = todayCareTasks(data.plants, data.careSchedules, today.epochDay)
        val count = tasks.size + careTasks.size
        Lead(dayLabel(today.epochDay, today.epochDay), if (count == 0) null else "돌볼 일이 ${count}개 있어요", titleTag = "today-date")
        if (accounts != null) AccountNotice(accounts, navigator, forgetDeleted)
        // N-1: the notice sits above today's list and never replaces it.
        if (notifications.blocked && data.schedules.isNotEmpty()) {
            Notice(MESSAGE_NOTIFICATIONS_BLOCKED, Res.drawable.leafdam_ic_bell, textTag = "notifications-blocked") {
                ActionButton("알림 설정 열기", "notification-settings", style = ButtonStyle.Outlined, onClick = notifications.onOpenSettings)
            }
        }
        if (count == 0) {
            if (data.plants.isEmpty()) {
                EmptyState("아직 식물이 없어요.", "첫 식물을 추가하면 돌볼 날을 여기서 알려 드려요.", "today-empty", Res.drawable.leafdam_scene_empty) {
                    ActionButton("식물 추가", "add-first-plant", it, ButtonStyle.Filled) { navigator.open(Screen.AddPlant) }
                }
            } else {
                EmptyState("오늘 할 일이 없어요.", "다음에 돌볼 날은 내 식물에서 볼 수 있어요.", "today-empty", Res.drawable.leafdam_scene_all_done)
            }
            return@ScreenScaffold
        }
        SectionHead("오늘 할 일")
        val filledFree = accountState !is AccountState.ReauthRequired
        tasks.forEachIndexed { index, task ->
            val plant = task.plant
            TaskCard(plant, data.covers[plant.id], photos, refreshKey, "물주기", task.schedule.nextDueEpochDay, today, "today-item-${plant.id}", navigator) {
                ButtonGroup {
                    for ((kind, name) in listOf(COMPLETED to "done", SNOOZED to "snooze", SKIPPED to "skip")) {
                        val tag = "$name-${plant.id}"
                        ActionButton(
                            kindLabel(kind),
                            tag,
                            style = if (kind == COMPLETED && index == 0 && filledFree) ButtonStyle.Filled else ButtonStyle.Outlined,
                            locked = saving != null,
                            busy = saving == tag,
                            description = "${plant.name} 물주기 ${kindLabel(kind)}",
                        ) { close(tag, task, kind) }
                    }
                }
            }
        }
        // Fertilizing and repotting due today or overdue, under the waterings (docs/care-schedules.md).
        careTasks.forEachIndexed { index, task ->
            val plant = task.plant
            val label = careLabel(task.schedule.type)
            val key = "${task.schedule.type.stored}-${plant.id}"
            val tag = "care-done-$key"
            TaskCard(plant, data.covers[plant.id], photos, refreshKey, label, task.schedule.nextDueEpochDay, today, "today-care-$key", navigator) {
                ActionButton(
                    "$label 완료",
                    tag,
                    Modifier.fillMaxWidth(),
                    if (tasks.isEmpty() && index == 0 && filledFree) ButtonStyle.Filled else ButtonStyle.Outlined,
                    locked = saving != null,
                    busy = saving == tag,
                    description = "${plant.name} $label 완료",
                ) { complete(tag, task) }
            }
        }
    }
}

@Composable
private fun TaskCard(
    plant: Plant,
    cover: String?,
    photos: GrowthPhotos,
    refreshKey: Int,
    label: String,
    due: Long,
    today: Today,
    tag: String,
    navigator: ScreenNavigator,
    buttons: @Composable () -> Unit,
) {
    AppCard {
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .clickable(onClickLabel = "상세 보기", role = Role.Button) { navigator.open(Screen.PlantDetail(plant.id)) }
                .tagged(tag),
            Arrangement.spacedBy(Spacing.md),
            Alignment.CenterVertically,
        ) {
            PlantPicture(plant.id, cover, photos, refreshKey, Modifier.size(72.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.xs)) {
                AppText(plant.name, role = TextRole.Title)
                if (due == today.epochDay) {
                    AppText("오늘 $label", role = TextRole.Supporting)
                } else {
                    AppText("$label ${dateText(due, today.epochDay)} 예정", role = TextRole.Supporting)
                    Badge(dueLabel(due, today.epochDay), problem = true)
                }
            }
        }
        buttons()
    }
}
