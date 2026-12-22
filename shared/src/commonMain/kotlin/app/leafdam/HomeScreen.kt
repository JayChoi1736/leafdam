package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncStatuses
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.schedule.CareTask
import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.TodayTask
import app.leafdam.schedule.todayCareTasks
import app.leafdam.schedule.todayTasks
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.MESSAGE_DELETED_FILES_LEFT
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.careCloseMessage
import app.leafdam.ui.careLabel
import app.leafdam.ui.closeMessage
import app.leafdam.ui.deletedMessage
import app.leafdam.ui.deletedPlantNotice
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.kindLabel
import app.leafdam.ui.reauthMessage
import app.leafdam.ui.relativeDueLabel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.launch

private data class HomeData(val plants: List<Plant>, val schedules: List<WateringSchedule>, val careSchedules: List<CareSchedule>)

@Composable
internal fun HomeScreen(
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    deletes: DeleteConflicts,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    navigator: Navigator,
    notifications: NotificationUi,
    accounts: Accounts?,
    sync: SyncStatuses,
    forgetDeleted: suspend (String) -> Boolean,
) {
    var reload by remember { mutableIntStateOf(0) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val data = produceState<HomeData?>(null, refreshKey, reload) {
        value = HomeData(plants.getAll(), schedules.getAll(), care.schedules())
    }.value
    // Plants deleted here whose deletion met another device's change: they are gone from the list,
    // so they are reached from here (CF-2). Read again whenever the queue changes.
    val heldDeletes = produceState(emptyList<DeleteConflict>(), refreshKey, reload, sync) { value = deletes.deletedPlants() }.value

    fun close(task: TodayTask, kind: WateringEventKind) {
        if (busy) return // a second tap before the first write finishes is dropped here; the store drops the rest
        busy = true
        scope.launch {
            message = try {
                val now = clock.nowMillis()
                val eventId = "w-${task.plant.id}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
                closeMessage(
                    task.plant.name,
                    watering.close(task.plant.id, task.schedule.nextDueEpochDay, kind, eventId, now, clock.zone()),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            busy = false
            reload++
        }
    }

    /** 완료 on a fertilizing or repotting in today's list, guarded against double taps like [close]. */
    fun complete(task: CareTask) {
        if (busy) return
        busy = true
        scope.launch {
            message = try {
                val now = clock.nowMillis()
                val type = task.schedule.type
                val id = "c-${task.plant.id}-${type.stored}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
                careCloseMessage(task.plant.name, type, care.complete(task.plant.id, type, task.schedule.nextDueEpochDay, id, now, clock.zone()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            busy = false
            reload++
        }
    }

    ScreenColumn {
        Title(APP_NAME)
        accounts?.let { AccountSummary(it, navigator, forgetDeleted) }
        if (data == null) return@ScreenColumn
        // WD-7: recomputed from the loaded rows as soon as today changes, with no reload.
        val tasks = todayTasks(data.plants, data.schedules, today.epochDay)
        val careTasks = todayCareTasks(data.plants, data.careSchedules, today.epochDay)
        val scheduleOf = data.schedules.associateBy { it.plantId }
        message?.let { BasicText(it, Modifier.testTag("action-message"), style = BodyStyle) }
        // N-1: the notice sits above today's list and never replaces it.
        if (notifications.blocked && data.schedules.isNotEmpty()) {
            BasicText(MESSAGE_NOTIFICATIONS_BLOCKED, Modifier.testTag("notifications-blocked"), style = ErrorStyle)
            ActionButton("알림 설정 열기", "notification-settings", onClick = notifications.onOpenSettings)
        }
        Section("오늘 할 일 · ${formatEpochDay(today.epochDay)}")
        if (tasks.isEmpty()) {
            BasicText("오늘 물 줄 식물이 없어요.", Modifier.testTag("today-empty"), style = SecondaryStyle)
        }
        tasks.forEach { task ->
            val due = task.schedule.nextDueEpochDay
            val overdue = task.status == DueStatus.OVERDUE
            Card("today-item-${task.plant.id}", onClick = { navigator.open(Screen.PlantDetail(task.plant.id)) }) {
                BasicText(task.plant.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                BasicText(
                    "물주기 ${if (overdue) "연체" else "오늘"} · ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                    style = if (overdue) ErrorStyle else BodyStyle,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((kind, tag) in listOf(COMPLETED to "done", SNOOZED to "snooze", SKIPPED to "skip")) {
                    ActionButton(
                        kindLabel(kind),
                        "$tag-${task.plant.id}",
                        enabled = !busy,
                        primary = kind == COMPLETED,
                        modifier = Modifier.weight(1f),
                        description = "${task.plant.name} ${kindLabel(kind)}",
                    ) { close(task, kind) }
                }
            }
        }
        // Fertilizing and repotting due today or overdue, under the waterings (docs/care-schedules.md).
        careTasks.forEach { task ->
            val label = careLabel(task.schedule.type)
            val key = "${task.schedule.type.stored}-${task.plant.id}"
            val due = task.schedule.nextDueEpochDay
            val overdue = task.status == DueStatus.OVERDUE
            Card("today-care-$key", onClick = { navigator.open(Screen.PlantDetail(task.plant.id)) }) {
                BasicText(task.plant.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                BasicText(
                    "$label ${if (overdue) "연체" else "오늘"} · ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                    style = if (overdue) ErrorStyle else BodyStyle,
                )
            }
            ActionButton(
                "$label 완료",
                "care-done-$key",
                enabled = !busy,
                primary = true,
                description = "${task.plant.name} $label 완료",
            ) { complete(task) }
        }
        Section("내 식물")
        heldDeletes.forEach { held ->
            Card("held-delete-${held.plantId}", onClick = { navigator.open(Screen.Conflicts(held.plantId)) }, "확인하기") {
                BasicText(deletedPlantNotice(held), style = ErrorStyle)
            }
        }
        if (data.plants.isEmpty()) {
            BasicText("아직 등록한 식물이 없어요. '식물 추가'로 시작해 보세요.", Modifier.testTag("plants-empty"), style = SecondaryStyle)
        }
        data.plants.forEach { plant ->
            Card("plant-item-${plant.id}", onClick = { navigator.open(Screen.PlantDetail(plant.id)) }) {
                BasicText(plant.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                plant.location?.let { BasicText("장소: $it", style = SecondaryStyle) }
                val schedule = scheduleOf[plant.id]
                BasicText(
                    if (schedule == null) {
                        "물주기 일정 없음"
                    } else {
                        val due = schedule.nextDueEpochDay
                        "다음 물주기 ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})"
                    },
                    style = SecondaryStyle,
                )
                SyncLine(sync.anyOfPlant(plant.id), "sync-plant-${plant.id}")
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionButton("식물 추가", "add-plant", primary = true) { navigator.open(Screen.AddPlant) }
    }
}

/**
 * The account line on the home screen: sign-in entry, the signed-in address, the re-auth or deletion
 * notice. [forgetDeleted] answers false while a photo file of the deleted account is left; the
 * notice then stays and says so.
 */
@Composable
internal fun AccountSummary(accounts: Accounts, navigator: Navigator, forgetDeleted: suspend (String) -> Boolean) {
    val state by accounts.state.collectAsState()
    val scope = rememberCoroutineScope()
    when (val current = state) {
        AccountState.Loading -> Unit
        AccountState.SignedOut -> ActionButton("로그인 · 가입", "open-account") { navigator.open(Screen.Account) }
        is AccountState.SignedIn -> {
            BasicText("로그인: ${current.email ?: "이메일 없는 계정"}", Modifier.testTag("account-summary"), style = SecondaryStyle)
            if (current.offline) BasicText(MESSAGE_ACCOUNT_OFFLINE, Modifier.testTag("account-offline"), style = SecondaryStyle)
            ActionButton("계정", "open-account") { navigator.open(Screen.Account) }
        }
        is AccountState.ReauthRequired -> {
            BasicText(reauthMessage(current.account), Modifier.testTag("reauth-notice"), style = ErrorStyle)
            ActionButton("다시 로그인", "open-account") { navigator.open(Screen.Account) }
        }
        is AccountState.Deleted -> {
            var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
            BasicText(deletedMessage(current.account), Modifier.testTag("account-deleted-notice"), style = ErrorStyle)
            if (filesLeft) BasicText(MESSAGE_DELETED_FILES_LEFT, Modifier.testTag("deleted-files-left"), style = ErrorStyle)
            ActionButton("확인", "deleted-ack") { scope.launch { filesLeft = !forgetDeleted(current.account.userId) } }
        }
    }
}
