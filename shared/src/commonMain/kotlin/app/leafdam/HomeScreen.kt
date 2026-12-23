package app.leafdam

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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

private enum class HomeEmphasis { REAUTH, WATERING, CARE, ADD_PLANT }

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
    val accountState = accounts?.state?.collectAsState()?.value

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
        Brand(heading = true)
        accounts?.let { AccountSummary(it, navigator, forgetDeleted) }
        if (data == null) return@ScreenColumn
        // WD-7: recomputed from the loaded rows as soon as today changes, with no reload.
        val tasks = todayTasks(data.plants, data.schedules, today.epochDay)
        val careTasks = todayCareTasks(data.plants, data.careSchedules, today.epochDay)
        val scheduleOf = data.schedules.associateBy { it.plantId }
        val emphasis = when {
            accountState is AccountState.ReauthRequired -> HomeEmphasis.REAUTH
            tasks.isNotEmpty() -> HomeEmphasis.WATERING
            careTasks.isNotEmpty() -> HomeEmphasis.CARE
            else -> HomeEmphasis.ADD_PLANT
        }
        message?.let { AppText(it, Modifier.testTag("action-message")) }
        // N-1: the notice sits above today's list and never replaces it.
        val notice = notifications.blocked && data.schedules.isNotEmpty()
        if (notice) {
            AppText(MESSAGE_NOTIFICATIONS_BLOCKED, Modifier.testTag("notifications-blocked"), TextRole.Supporting)
            ActionButton("알림 설정 열기", "notification-settings", onClick = notifications.onOpenSettings)
        }
        // AccountSummary shows nothing without an account or while it loads.
        val titleRightAbove = (accountState == null || accountState == AccountState.Loading) && message == null && !notice
        Section("오늘 할 일", detail = formatEpochDay(today.epochDay), afterTitle = titleRightAbove)
        if (tasks.isEmpty()) {
            AppText("오늘 물 줄 식물이 없어요.", Modifier.testTag("today-empty"), TextRole.Supporting)
        }
        tasks.forEachIndexed { index, task ->
            val due = task.schedule.nextDueEpochDay
            val overdue = task.status == DueStatus.OVERDUE
            ListRow("today-item-${task.plant.id}", onClick = { navigator.open(Screen.PlantDetail(task.plant.id)) }) {
                AppText(task.plant.name, role = TextRole.Strong)
                if (overdue) {
                    AppText("물주기 · 예정일 ${formatEpochDay(due)}, ${relativeDueLabel(due, today.epochDay)}", role = TextRole.Supporting)
                } else {
                    AppText("오늘 물주기")
                }
            }
            ActionRow(
                listOf(COMPLETED to "done", SNOOZED to "snooze", SKIPPED to "skip").map { (kind, tag) ->
                    val filled = kind == COMPLETED && emphasis == HomeEmphasis.WATERING && index == 0
                    Action(
                        kindLabel(kind),
                        "$tag-${task.plant.id}",
                        style = if (filled) ButtonStyle.Filled else ButtonStyle.Outlined,
                        enabled = !busy,
                        description = "${task.plant.name} ${kindLabel(kind)}",
                    ) { close(task, kind) }
                },
            )
        }
        // Fertilizing and repotting due today or overdue, under the waterings (docs/care-schedules.md).
        careTasks.forEachIndexed { index, task ->
            val label = careLabel(task.schedule.type)
            val key = "${task.schedule.type.stored}-${task.plant.id}"
            val due = task.schedule.nextDueEpochDay
            val overdue = task.status == DueStatus.OVERDUE
            ListRow("today-care-$key", onClick = { navigator.open(Screen.PlantDetail(task.plant.id)) }) {
                AppText(task.plant.name, role = TextRole.Strong)
                if (overdue) {
                    AppText("$label · 예정일 ${formatEpochDay(due)}, ${relativeDueLabel(due, today.epochDay)}", role = TextRole.Supporting)
                } else {
                    AppText("오늘 $label")
                }
            }
            ActionButton(
                "$label 완료",
                "care-done-$key",
                enabled = !busy,
                style = if (emphasis == HomeEmphasis.CARE && index == 0) ButtonStyle.Filled else ButtonStyle.Text,
                description = "${task.plant.name} $label 완료",
            ) { complete(task) }
        }
        Section("내 식물")
        heldDeletes.forEach { held ->
            ListRow("held-delete-${held.plantId}", onClick = { navigator.open(Screen.Conflicts(held.plantId)) }, "확인하기") {
                AppText(deletedPlantNotice(held), role = TextRole.Supporting)
            }
        }
        if (data.plants.isEmpty()) {
            AppText("등록한 식물이 없어요.", Modifier.testTag("plants-empty"), TextRole.Supporting)
        }
        data.plants.forEach { plant ->
            ListRow("plant-item-${plant.id}", onClick = { navigator.open(Screen.PlantDetail(plant.id)) }) {
                AppText(plant.name, role = TextRole.Strong)
                plant.location?.let { AppText("장소: $it", role = TextRole.Supporting) }
                val schedule = scheduleOf[plant.id]
                AppText(
                    if (schedule == null) {
                        "물주기 일정 없음"
                    } else {
                        val due = schedule.nextDueEpochDay
                        if (due == today.epochDay) {
                            "다음 물주기: 오늘"
                        } else {
                            "다음 물주기 ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})"
                        }
                    },
                    role = TextRole.Supporting,
                )
                SyncLine(sync.anyOfPlant(plant.id), "sync-plant-${plant.id}")
            }
        }
        Spacer(Modifier.height(Spacing.sm))
        ActionButton(
            "식물 추가",
            "add-plant",
            style = if (emphasis == HomeEmphasis.ADD_PLANT) ButtonStyle.Filled else ButtonStyle.Text,
        ) { navigator.open(Screen.AddPlant) }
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
            AppText("로그인: ${current.email ?: "이메일 없는 계정"}", Modifier.testTag("account-summary"), TextRole.Supporting)
            if (current.offline) AppText(MESSAGE_ACCOUNT_OFFLINE, Modifier.testTag("account-offline"), TextRole.Supporting)
            ActionButton("계정", "open-account") { navigator.open(Screen.Account) }
        }
        is AccountState.ReauthRequired -> {
            AppText(reauthMessage(current.account), Modifier.testTag("reauth-notice"), TextRole.Error)
            ActionButton("다시 로그인", "open-account", style = ButtonStyle.Filled) { navigator.open(Screen.Account) }
        }
        is AccountState.Deleted -> {
            var filesLeft by remember(current.account.userId) { mutableStateOf(false) }
            AppText(deletedMessage(current.account), Modifier.testTag("account-deleted-notice"), TextRole.Supporting)
            if (filesLeft) AppText(MESSAGE_DELETED_FILES_LEFT, Modifier.testTag("deleted-files-left"), TextRole.Error)
            ActionButton("확인", "deleted-ack") { scope.launch { filesLeft = !forgetDeleted(current.account.userId) } }
        }
    }
}
