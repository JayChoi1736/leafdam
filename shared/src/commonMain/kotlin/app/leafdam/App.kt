package app.leafdam

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.data.AccountExports
import app.leafdam.data.AccountPartitions
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.DeleteRepeatResult
import app.leafdam.data.EditConflict
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PhotoPick
import app.leafdam.data.Plant
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.dueAfterIfKind
import app.leafdam.data.exportFileName
import app.leafdam.data.syncStatuses
import app.leafdam.schedule.CareTask
import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.TodayTask
import app.leafdam.schedule.dueStatus
import app.leafdam.schedule.epochDayAt
import app.leafdam.schedule.todayCareTasks
import app.leafdam.schedule.todayTasks
import app.leafdam.ui.CONFLICTS_NONE
import app.leafdam.ui.CONFLICT_SCREEN_INTRO
import app.leafdam.ui.CONFLICT_SCREEN_TITLE
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.EventEdit
import app.leafdam.ui.MAX_SCHEDULE_DAYS
import app.leafdam.ui.MESSAGE_CONFLICT_GONE
import app.leafdam.ui.MESSAGE_EDIT_REFUSED
import app.leafdam.ui.MESSAGE_NOT_A_REPEAT
import app.leafdam.ui.MESSAGE_PHOTO_LOST
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_NOT_FETCHED
import app.leafdam.ui.MESSAGE_PLANT_WAITS_FOR_CONFLICT
import app.leafdam.ui.MESSAGE_REPEAT_WAITS_FOR_CONFLICT
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.PlantInput
import app.leafdam.ui.careCancelQuestion
import app.leafdam.ui.careCloseMessage
import app.leafdam.ui.careHistoryLine
import app.leafdam.ui.careLabel
import app.leafdam.ui.careSameDayDeleteQuestion
import app.leafdam.ui.careSameDayNotice
import app.leafdam.ui.closeMessage
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.conflictRecordLabel
import app.leafdam.ui.conflictValueText
import app.leafdam.ui.deleteChoiceLabel
import app.leafdam.ui.deleteConflictHint
import app.leafdam.ui.deleteConflictText
import app.leafdam.ui.deleteConflictTitle
import app.leafdam.ui.deletedPlantNotice
import app.leafdam.ui.editConfirmation
import app.leafdam.ui.editMessage
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.growthSummary
import app.leafdam.ui.historyLine
import app.leafdam.ui.kindLabel
import app.leafdam.ui.parseGrowthInput
import app.leafdam.ui.parsePlantInput
import app.leafdam.ui.parseScheduleInput
import app.leafdam.ui.photoRetryable
import app.leafdam.ui.photoSyncLabel
import app.leafdam.ui.pickMessage
import app.leafdam.ui.plantDeleteQuestion
import app.leafdam.ui.relativeDueLabel
import app.leafdam.ui.sameDayDeleteQuestion
import app.leafdam.ui.sameDayNotice
import app.leafdam.ui.syncLabel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

const val APP_NAME = "잎담"
const val APP_ROOT_TAG = "app-root"

/**
 * Where "today" comes from. WD-1: the device's current zone, read again on every call
 * ([todayUpdates] keeps the screens current, WD-7). Tests swap in a fixed instant and zone.
 */
class AppClock(val nowMillis: () -> Long, val zone: () -> TimeZone) {
    fun todayEpochDay(): Long = epochDayAt(nowMillis(), zone())

    fun today(): Today = zone().let { Today(epochDayAt(nowMillis(), it), it) }

    companion object {
        val System = AppClock({ Clock.System.now().toEpochMilliseconds() }, { TimeZone.currentSystemDefault() })
    }
}

const val MESSAGE_NOTIFICATIONS_BLOCKED = "알림이 꺼져 있어 물주기 알림을 보낼 수 없어요. 오늘 할 일은 앱에서 계속 확인할 수 있어요."

/**
 * Watering reminders as the screens see them (NP-1); the activity owns the Android side.
 * [blocked]: reminders cannot be shown now (permission denied or notifications turned off), so today's
 * list shows a notice with [onOpenSettings]. [onScheduleSaved] runs after a schedule is saved; the
 * activity asks for the notification permission on the first save.
 */
class NotificationUi(val blocked: Boolean, val onOpenSettings: () -> Unit, val onScheduleSaved: () -> Unit) {
    companion object {
        val None = NotificationUi(blocked = false, onOpenSettings = {}, onScheduleSaved = {})
    }
}

sealed interface Screen {
    data object Home : Screen
    data object AddPlant : Screen
    data class PlantDetail(val plantId: Long) : Screen
    data class EditPlant(val plantId: Long) : Screen
    data class EditSchedule(val plantId: Long) : Screen

    /** Set or change the plant's fertilizing or repotting schedule. */
    data class EditCareSchedule(val plantId: Long, val type: CareType) : Screen

    /** Correct or cancel the plant's latest editable watering event. */
    data class EditEvent(val plantId: Long) : Screen

    /** Write a growth record of the plant, or edit its record [recordId]. */
    data class EditGrowth(val plantId: Long, val recordId: String?) : Screen

    /** Pick one of the two values of each record of the plant that conflicts with another device's change (CF-1). */
    data class Conflicts(val plantId: Long) : Screen

    /** Rule-based cycle suggestions for the plant's watering, fertilizing and repotting schedules. */
    data class Suggestions(val plantId: Long) : Screen

    /** Sign in, sign up, sign out or sign in again after the session ended. */
    data object Account : Screen
}

/** Back stack of screens. Survives configuration changes (font scale, rotation) through [Saver]. */
class Navigator(initial: List<Screen> = listOf(Screen.Home)) {
    var stack by mutableStateOf(initial)
        private set
    val current: Screen get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1

    fun open(screen: Screen) {
        stack = stack + screen
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        stack = stack.dropLast(1)
        return true
    }

    /**
     * Drops every screen but home, keeping the account screen on top when it is open, so the
     * next partition never lands on the last one's screens (ACC-03, ACC-05).
     */
    fun showHome() {
        stack = if (current == Screen.Account) listOf(Screen.Home, Screen.Account) else listOf(Screen.Home)
    }

    companion object {
        val Saver = listSaver<Navigator, String>(
            save = { navigator -> navigator.stack.map(::encode) },
            restore = { saved -> Navigator(saved.map(::decode)) },
        )

        private fun encode(screen: Screen): String = when (screen) {
            Screen.Home -> "home"
            Screen.AddPlant -> "add"
            is Screen.PlantDetail -> "detail:${screen.plantId}"
            is Screen.EditPlant -> "edit:${screen.plantId}"
            is Screen.EditSchedule -> "schedule:${screen.plantId}"
            is Screen.EditCareSchedule -> "care-schedule:${screen.type.name}:${screen.plantId}"
            is Screen.EditEvent -> "event:${screen.plantId}"
            is Screen.EditGrowth -> "growth:${screen.plantId}" + (screen.recordId?.let { ":$it" } ?: "")
            is Screen.Conflicts -> "conflicts:${screen.plantId}"
            is Screen.Suggestions -> "suggest:${screen.plantId}"
            Screen.Account -> "account"
        }

        private fun decode(value: String): Screen {
            if (value.startsWith("growth:")) {
                val parts = value.split(':', limit = 3)
                val plantId = parts[1].toLongOrNull() ?: return Screen.Home
                return Screen.EditGrowth(plantId, parts.getOrNull(2)?.takeIf { it.isNotBlank() })
            }
            if (value.startsWith("care-schedule:")) {
                val parts = value.split(':')
                val type = CareType.entries.firstOrNull { it.name == parts.getOrNull(1) } ?: return Screen.Home
                val plantId = parts.getOrNull(2)?.toLongOrNull() ?: return Screen.Home
                return Screen.EditCareSchedule(plantId, type)
            }
            val id = value.substringAfter(':', "").toLongOrNull()
            return when {
                value == "add" -> Screen.AddPlant
                value == "account" -> Screen.Account
                value.startsWith("detail:") && id != null -> Screen.PlantDetail(id)
                value.startsWith("edit:") && id != null -> Screen.EditPlant(id)
                value.startsWith("schedule:") && id != null -> Screen.EditSchedule(id)
                value.startsWith("event:") && id != null -> Screen.EditEvent(id)
                value.startsWith("conflicts:") && id != null -> Screen.Conflicts(id)
                value.startsWith("suggest:") && id != null -> Screen.Suggestions(id)
                else -> Screen.Home
            }
        }
    }
}

private val Green = Color(0xFF2E6B30)
private val TextColor = Color(0xFF1B1B1B)
private val SecondaryText = Color(0xFF4A4A4A)
private val ErrorColor = Color(0xFFB00020)
private val Outline = Color(0xFF8A8A8A)
private val Shape = RoundedCornerShape(8.dp)

private val TitleStyle = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextColor)
private val SectionStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
internal val BodyStyle = TextStyle(fontSize = 16.sp, color = TextColor)
internal val SecondaryStyle = TextStyle(fontSize = 15.sp, color = SecondaryText)
internal val ErrorStyle = TextStyle(fontSize = 15.sp, color = ErrorColor)

/**
 * The local plant screens: today's list with complete/snooze/skip, plants, plant add/edit, plant
 * detail with watering history and growth records, schedule edit, correcting or canceling the
 * latest record, and the growth record form with a photo from the system picker ([photos]).
 * Every screen reloads from [database] when it opens and whenever [refreshKey] changes (the
 * activity bumps it on each resume). Today's list, overdue marks and relative due dates follow
 * [today], which the activity keeps current from [todayUpdates], so they change at once when
 * midnight passes or the zone changes while a screen stays open (WD-7).
 *
 * [accounts] is null when no server is configured; the account entry is then hidden and the app
 * works with local records only. [google] is null when no Google web client ID is configured, which
 * hides the Google button (docs/auth-client.md).
 *
 * Every screen but the account screen shows only the active partition (docs/account-partition.md).
 * When it switches, those screens start over from home with nothing kept from the last partition.
 * [unsent] counts and sends an account's waiting changes before it signs out (CF-5). Records the
 * server has not confirmed yet say so under them, and the line goes away once they are sent
 * (docs/sync-push.md).
 *
 * [exports] saves the signed-in account's records as one ZIP where the user picks
 * (docs/export-format.md); the account screen suggests a file name with [today]'s date. Null hides it.
 */
@Composable
fun App(
    database: LeafdamDatabase,
    photos: GrowthPhotos,
    navigator: Navigator,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    notifications: NotificationUi = NotificationUi.None,
    accounts: Accounts? = null,
    google: GoogleIdTokens? = null,
    unsent: UnsentChanges = UnsentChanges.None,
    exports: AccountExports? = null,
) {
    val plants = remember(database) { PlantRepository(database) }
    val schedules = remember(database) { WateringScheduleRepository(database) }
    val watering = remember(database) { WateringRepository(database) }
    val growth = remember(database) { GrowthRepository(database) }
    val care = remember(database) { CareRepository(database) }
    val conflicts = remember(database) { SyncConflicts(database) }
    val deletes = remember(database) { DeleteConflicts(database) }
    val partitions = remember(database) { AccountPartitions(database) }
    // The user saw that the server deleted an account: what is left of it here goes, files included, then the app signs out.
    // While storage keeps a photo file of it, the notice stays (false), so the next try still finds the file (ACC-08).
    val forgetDeleted: suspend (String) -> Boolean = remember(partitions, photos, accounts) {
        { userId ->
            partitions.removeAccount(userId) { photos.delete(it) }.also { gone -> if (gone) accounts?.acknowledgeDeleted() }
        }
    }
    val partition by remember(partitions) { partitions.activeFlow() }.collectAsState(initial = null)
    // What has not reached the server, live: a label leaves the screen as soon as its change is sent.
    val sync by remember(database) { database.syncStatuses() }.collectAsState(initial = SyncStatuses.None)
    // The partition the screens below were built for, and a key that changes only when it switches:
    // the first read at start changes nothing, so the first screen is drawn as soon as before.
    var shownPartition by remember { mutableStateOf<Partition?>(null) }
    var switches by remember { mutableIntStateOf(0) }
    LaunchedEffect(partition) {
        val now = partition ?: return@LaunchedEffect
        if (shownPartition != null && shownPartition != now) {
            navigator.showHome()
            switches++
        }
        shownPartition = now
    }
    Box(
        modifier = Modifier.fillMaxSize().background(Color.White).windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag(APP_ROOT_TAG),
    ) {
        val screen = navigator.current
        if (screen == Screen.Account) {
            AccountScreen(
                accounts, google, navigator, partitions, unsent, forgetDeleted,
                exports, exportFileName(LocalDate.fromEpochDays(today.epochDay)),
            )
            return@Box
        }
        // A switch reached the screen: nothing of the last partition's screens is drawn again.
        if (partition != null && shownPartition != null && partition != shownPartition) return@Box
        key(switches) {
            when (screen) {
                Screen.Home -> HomeScreen(
                    plants, schedules, watering, care, deletes, clock, refreshKey, today, navigator, notifications, accounts, sync, forgetDeleted,
                )
                Screen.AddPlant -> PlantForm(
                    title = "식물 추가",
                    initial = null,
                    onSave = { plants.add(it.name, it.location) },
                    navigator = navigator,
                )
                is Screen.PlantDetail -> PlantDetailScreen(
                    screen.plantId, plants, schedules, watering, care, growth, conflicts, deletes, photos, refreshKey, today, navigator, sync,
                    unsent, clock,
                )
                is Screen.EditPlant -> {
                    val plant = produceState<Plant?>(null, screen.plantId) { value = plants.get(screen.plantId) }.value
                    if (plant != null) {
                        PlantForm(
                            title = "이름·장소 수정",
                            initial = plant,
                            onSave = { plants.update(plant.copy(name = it.name, location = it.location)) },
                            navigator = navigator,
                        )
                    }
                }
                is Screen.EditSchedule -> ScheduleForm(
                    screen.plantId,
                    label = "물주기",
                    maxDays = MAX_SCHEDULE_DAYS,
                    load = {
                        val saved = schedules.scheduleFor(screen.plantId)
                        ScheduleFormData(plants.get(screen.plantId), saved?.intervalDays, saved?.nextDueEpochDay)
                    },
                    save = { interval, nextDue -> schedules.save(WateringSchedule(screen.plantId, interval, nextDue)) },
                    clock, today, navigator, notifications.onScheduleSaved,
                )
                // No reminders for these yet: today's list shows them (docs/care-schedules.md).
                is Screen.EditCareSchedule -> ScheduleForm(
                    screen.plantId,
                    label = careLabel(screen.type),
                    maxDays = screen.type.maxIntervalDays,
                    load = {
                        val saved = care.scheduleFor(screen.plantId, screen.type)
                        ScheduleFormData(plants.get(screen.plantId), saved?.intervalDays, saved?.nextDueEpochDay)
                    },
                    save = { interval, nextDue -> care.saveSchedule(CareSchedule(screen.plantId, screen.type, interval, nextDue)) },
                    clock, today, navigator, onSaved = {},
                )
                is Screen.EditEvent -> EditEventScreen(screen.plantId, plants, schedules, watering, clock, today, navigator)
                is Screen.EditGrowth -> GrowthForm(screen.plantId, screen.recordId, plants, growth, photos, clock, navigator)
                is Screen.Conflicts -> ConflictScreen(screen.plantId, plants, conflicts, deletes, photos, today, navigator)
                is Screen.Suggestions -> SuggestionScreen(screen.plantId, plants, schedules, watering, care, refreshKey, today, navigator)
                Screen.Account -> Unit
            }
        }
    }
}

private data class HomeData(val plants: List<Plant>, val schedules: List<WateringSchedule>, val careSchedules: List<CareSchedule>)

@Composable
private fun HomeScreen(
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

private data class DetailData(
    val plant: Plant?,
    val schedule: WateringSchedule?,
    val history: List<WateringEvent>,
    val sameDay: List<SameDayCompletions>,
    val editable: WateringEvent?,
    val growth: List<GrowthRecord>,
    val careSchedules: Map<CareType, CareSchedule>,
    /** Newest first. */
    val careHistory: List<CareCompletion>,
    val careSameDay: List<CareSameDay>,
    val cancelable: Map<CareType, CareCompletion>,
)

@Composable
private fun PlantDetailScreen(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    navigator: Navigator,
    sync: SyncStatuses,
    unsent: UnsentChanges,
    clock: AppClock,
) {
    var reload by remember { mutableIntStateOf(0) }
    val data = produceState<DetailData?>(null, plantId, refreshKey, reload) {
        value = DetailData(
            plants.get(plantId),
            schedules.scheduleFor(plantId),
            watering.historyFor(plantId).asReversed(),
            watering.sameDayCompletionsFor(plantId),
            watering.editableEvent(plantId),
            growth.recordsFor(plantId),
            CareType.entries.mapNotNull { type -> care.scheduleFor(plantId, type)?.let { type to it } }.toMap(),
            care.historyFor(plantId).asReversed(),
            care.sameDayFor(plantId),
            CareType.entries.mapNotNull { type -> care.cancelable(plantId, type)?.let { type to it } }.toMap(),
        )
    }.value
    // CF-1, CF-2, CF-3: records of this plant that wait for the user's pick, read again whenever the queue changes.
    // Only a plant with a conflict line is read at all, so the usual screen costs no extra query.
    val hasConflict = sync.anyOfPlant(plantId) == SyncState.CONFLICT
    val conflictCount = produceState(0, plantId, refreshKey, sync) {
        value = if (hasConflict) conflicts.forPlant(plantId).size + deletes.forPlant(plantId).size else 0
    }.value
    var pendingRepeat by rememberSaveable { mutableStateOf<String?>(null) }
    var repeatMessage by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var askDeletePlant by rememberSaveable { mutableStateOf(false) }
    var plantMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun deletePlant() {
        if (deleting) return
        deleting = true
        scope.launch {
            plantMessage = try {
                when (val result = plants.delete(plantId)) {
                    is PlantDeleteResult.Deleted -> {
                        result.photoIds.forEach { photos.delete(it) }
                        navigator.showHome()
                        null
                    }
                    PlantDeleteResult.WaitsForConflict -> MESSAGE_PLANT_WAITS_FOR_CONFLICT
                    PlantDeleteResult.NotFound -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            askDeletePlant = false
            deleting = false
            reload++
        }
    }

    fun deleteRepeat(eventId: String) {
        if (deleting) return
        deleting = true
        scope.launch {
            repeatMessage = try {
                when (watering.deleteRepeat(eventId)) {
                    DeleteRepeatResult.DELETED -> null
                    DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
                    DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            pendingRepeat = null
            deleting = false
            reload++
        }
    }

    // Fertilizing and repotting: one question open at a time, for a same-day repeat or the latest completion.
    var pendingCareRepeat by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCareCancel by rememberSaveable { mutableStateOf<String?>(null) }
    var careMessage by remember { mutableStateOf<String?>(null) }

    fun changeCare(change: suspend () -> String?) {
        if (deleting) return
        deleting = true
        scope.launch {
            careMessage = try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            pendingCareRepeat = null
            pendingCareCancel = null
            deleting = false
            reload++
        }
    }

    ScreenColumn {
        if (data == null) return@ScreenColumn
        val plant = data.plant
        if (plant == null) {
            Title("식물을 찾을 수 없어요")
        } else {
            Title(plant.name, Modifier.testTag("detail-name"))
            BasicText("장소: ${plant.location ?: "입력 안 함"}", Modifier.testTag("detail-location"), style = BodyStyle)
            SyncLine(sync.plant(plantId), "sync-detail-plant")
            if (conflictCount > 0) {
                ActionButton(conflictButtonLabel(conflictCount), "open-conflicts", primary = true) {
                    navigator.open(Screen.Conflicts(plantId))
                }
            }
            Section("물주기 일정")
            val schedule = data.schedule
            if (schedule == null) {
                BasicText("물주기 일정이 아직 없어요.", Modifier.testTag("detail-no-schedule"), style = SecondaryStyle)
            } else {
                val due = schedule.nextDueEpochDay
                BasicText("주기: ${schedule.intervalDays}일마다", Modifier.testTag("detail-interval"), style = BodyStyle)
                BasicText(
                    "다음 물주기: ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                    Modifier.testTag("detail-next-due"),
                    style = if (schedule.dueStatus(today.epochDay) == DueStatus.OVERDUE) ErrorStyle else BodyStyle,
                )
                SyncLine(sync.schedule(plantId), "sync-schedule")
            }
            Spacer(Modifier.height(8.dp))
            ActionButton("이름·장소 수정", "edit-plant") { navigator.open(Screen.EditPlant(plantId)) }
            ActionButton(if (schedule == null) "물주기 일정 설정" else "물주기 일정 수정", "edit-schedule") {
                navigator.open(Screen.EditSchedule(plantId))
            }
            Section("물주기 이력")
            if (data.history.isEmpty()) {
                BasicText("아직 기록이 없어요.", Modifier.testTag("history-empty"), style = SecondaryStyle)
            }
            data.history.forEachIndexed { index, event ->
                BasicText(
                    historyLine(event, today.zone),
                    Modifier.testTag("history-$index"),
                    style = if (event.isCanceled) SecondaryStyle else BodyStyle,
                )
                SyncLine(sync.event(event.id), "sync-history-$index")
            }
            // CF-4: both completions stay; the user may delete one of them.
            data.sameDay.forEachIndexed { index, day ->
                BasicText(sameDayNotice(day), Modifier.testTag("same-day-$index"), style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                if (pendingRepeat == day.repeat.id) {
                    BasicText(sameDayDeleteQuestion(day, today.zone), Modifier.testTag("delete-repeat-question"), style = BodyStyle)
                    ActionButton("지우기", "confirm-delete-repeat", enabled = !deleting, primary = true) { deleteRepeat(day.repeat.id) }
                    ActionButton("그만두기", "dismiss-delete-repeat", enabled = !deleting) { pendingRepeat = null }
                } else {
                    ActionButton("하나 지우기", "delete-repeat-$index", enabled = !deleting) {
                        pendingRepeat = day.repeat.id
                        repeatMessage = null
                    }
                }
            }
            repeatMessage?.let { BasicText(it, Modifier.testTag("repeat-message"), style = ErrorStyle) }
            data.editable?.let { event ->
                ActionButton("최근 기록 정정·취소 (${kindLabel(event.kind)})", "edit-event") {
                    navigator.open(Screen.EditEvent(plantId))
                }
            }
            CareSections(
                plantId, data, today, sync, navigator,
                pendingRepeat = pendingCareRepeat,
                pendingCancel = pendingCareCancel,
                message = careMessage,
                enabled = !deleting,
                ask = { repeat, cancel ->
                    pendingCareRepeat = repeat
                    pendingCareCancel = cancel
                    careMessage = null
                },
                deleteRepeat = { id ->
                    changeCare {
                        when (care.deleteRepeat(id)) {
                            DeleteRepeatResult.DELETED -> null
                            DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
                            DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
                        }
                    }
                },
                cancel = { id -> changeCare { editMessage(care.cancel(id, clock.nowMillis())) } },
            )
            Section("성장 기록")
            if (data.growth.isEmpty()) {
                BasicText("아직 성장 기록이 없어요.", Modifier.testTag("growth-empty"), style = SecondaryStyle)
            }
            data.growth.forEachIndexed { index, record ->
                val photo = record.photo
                val photoStatus = photo?.let { sync.photo(it.id) }
                Card("growth-$index", onClick = { navigator.open(Screen.EditGrowth(plantId, record.id)) }, "수정하기") {
                    BasicText(growthSummary(record), style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                    if (record.memo.isNotEmpty()) BasicText(record.memo, style = BodyStyle)
                    if (photo != null) {
                        val missing = if (sync.photoOnServer(photo.id)) MESSAGE_PHOTO_NOT_FETCHED else MESSAGE_PHOTO_MISSING
                        PhotoView(photos, photo.id, "성장 사진 ${formatEpochDay(record.epochDay)}", "growth-photo-$index", refreshKey, missing)
                    }
                    // The photo's way to the server is shown apart from the record's (P-1, P-4).
                    photoStatus?.let {
                        BasicText(
                            photoSyncLabel(it),
                            Modifier.testTag("photo-sync-$index"),
                            style = if (it.state == SyncState.WAITING) SecondaryStyle else ErrorStyle,
                        )
                    }
                    SyncLine(sync.growthRecord(record.id), "sync-growth-$index")
                }
                if (photo != null && photoStatus != null && photoRetryable(photoStatus)) {
                    ActionButton("사진 다시 올리기", "retry-photo-$index") { scope.launch { unsent.retryPhoto(photo.id) } }
                }
            }
            ActionButton("성장 기록 쓰기", "add-growth") { navigator.open(Screen.EditGrowth(plantId, null)) }
            // CF-3: the plant goes with everything under it, here and on the account's other devices.
            Section("식물 삭제")
            if (askDeletePlant) {
                BasicText(plantDeleteQuestion(plant.name), Modifier.testTag("delete-plant-question"), style = BodyStyle)
                ActionButton("지우기", "confirm-delete-plant", enabled = !deleting, primary = true) { deletePlant() }
                ActionButton("그만두기", "dismiss-delete-plant", enabled = !deleting) { askDeletePlant = false }
            } else {
                ActionButton("식물 삭제", "delete-plant", enabled = !deleting) {
                    askDeletePlant = true
                    plantMessage = null
                }
            }
            plantMessage?.let { BasicText(it, Modifier.testTag("plant-message"), style = ErrorStyle) }
        }
        ActionButton("목록으로", "back") { navigator.back() }
    }
}

/**
 * The plant's fertilizing and repotting: each schedule with its way to the form, then the history
 * newest first, CF-4 days with "하나 지우기", and taking back the latest completion of each type.
 * Questions are asked in place: [pendingRepeat] or [pendingCancel] is the completion asked about.
 */
@Composable
private fun CareSections(
    plantId: Long,
    data: DetailData,
    today: Today,
    sync: SyncStatuses,
    navigator: Navigator,
    pendingRepeat: String?,
    pendingCancel: String?,
    message: String?,
    enabled: Boolean,
    ask: (repeat: String?, cancel: String?) -> Unit,
    deleteRepeat: (String) -> Unit,
    cancel: (String) -> Unit,
) {
    Section("비료·분갈이 일정")
    for (type in CareType.entries) {
        val label = careLabel(type)
        val schedule = data.careSchedules[type]
        if (schedule == null) {
            BasicText("$label 일정이 아직 없어요.", Modifier.testTag("detail-care-${type.stored}"), style = SecondaryStyle)
        } else {
            val due = schedule.nextDueEpochDay
            BasicText(
                "$label: ${schedule.intervalDays}일마다 · 다음 ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                Modifier.testTag("detail-care-${type.stored}"),
                style = if (schedule.dueStatus(today.epochDay) == DueStatus.OVERDUE) ErrorStyle else BodyStyle,
            )
            SyncLine(sync.careSchedule(plantId, type), "sync-care-schedule-${type.stored}")
        }
        ActionButton(if (schedule == null) "$label 일정 설정" else "$label 일정 수정", "edit-care-${type.stored}") {
            navigator.open(Screen.EditCareSchedule(plantId, type))
        }
    }
    Section("관리 주기 제안")
    ActionButton("관리 주기 제안 받기", "open-suggestions") { navigator.open(Screen.Suggestions(plantId)) }
    Section("비료·분갈이 이력")
    if (data.careHistory.isEmpty()) {
        BasicText("아직 기록이 없어요.", Modifier.testTag("care-history-empty"), style = SecondaryStyle)
    }
    data.careHistory.forEachIndexed { index, completion ->
        BasicText(
            careHistoryLine(completion),
            Modifier.testTag("care-history-$index"),
            style = if (completion.isCanceled) SecondaryStyle else BodyStyle,
        )
        SyncLine(sync.careCompletion(completion.id), "sync-care-history-$index")
    }
    // CF-4: both completions stay; the user may delete one of them.
    data.careSameDay.forEachIndexed { index, day ->
        BasicText(careSameDayNotice(day), Modifier.testTag("care-same-day-$index"), style = BodyStyle.copy(fontWeight = FontWeight.Bold))
        if (pendingRepeat == day.repeat.id) {
            BasicText(careSameDayDeleteQuestion(day, today.zone), Modifier.testTag("care-delete-repeat-question"), style = BodyStyle)
            ActionButton("지우기", "confirm-care-delete-repeat", enabled = enabled, primary = true) { deleteRepeat(day.repeat.id) }
            ActionButton("그만두기", "dismiss-care-delete-repeat", enabled = enabled) { ask(null, null) }
        } else {
            ActionButton("하나 지우기", "care-delete-repeat-$index", enabled = enabled) { ask(day.repeat.id, null) }
        }
    }
    for ((type, completion) in data.cancelable) {
        val label = careLabel(type)
        val currentDue = data.careSchedules[type]?.nextDueEpochDay
        if (pendingCancel == completion.id && currentDue != null) {
            BasicText(careCancelQuestion(completion, currentDue), Modifier.testTag("care-cancel-question"), style = BodyStyle)
            ActionButton("취소하기", "confirm-care-cancel", enabled = enabled, primary = true) { cancel(completion.id) }
            ActionButton("그만두기", "dismiss-care-cancel", enabled = enabled) { ask(null, null) }
        } else {
            ActionButton("최근 $label 완료 취소", "cancel-care-${type.stored}", enabled = enabled) { ask(null, completion.id) }
        }
    }
    message?.let { BasicText(it, Modifier.testTag("care-message"), style = ErrorStyle) }
}

@Composable
private fun PlantForm(title: String, initial: Plant?, onSave: suspend (PlantInput.Valid) -> Unit, navigator: Navigator) {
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
private data class ScheduleFormData(val plant: Plant?, val intervalDays: Int?, val nextDueEpochDay: Long?)

/**
 * Sets or changes one schedule of a plant: watering, fertilizing or repotting ([label]), with an
 * interval of 1..[maxDays] days and the days until the next one. [save] stores it; [onSaved] runs after.
 */
@Composable
private fun ScheduleForm(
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

private data class EditEventData(val plant: Plant?, val schedule: WateringSchedule?, val event: WateringEvent?)

/**
 * Correct or cancel the plant's latest editable event. Nothing is written until the user picks
 * a change and then confirms the question that names the new due date.
 */
@Composable
private fun EditEventScreen(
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

/**
 * CF-1: each record of the plant whose change met another device's newer one on the server, with
 * both values in full. The user takes one whole value per record; nothing is merged. Picking this
 * device's value sends it again, the other device's value replaces this one here. CF-2, CF-3: each
 * deletion that met another device's change, with what was changed and both ways out. A plant
 * this device deleted is reached from the home screen and shown by the server's name. Goes back
 * once nothing is left to pick, or home when the plant is gone from this screen.
 */
@Composable
private fun ConflictScreen(
    plantId: Long,
    plants: PlantRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    today: Today,
    navigator: Navigator,
) {
    var reload by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val plant = produceState<Plant?>(null, plantId, reload) { value = plants.get(plantId) }.value
    val list = produceState<List<EditConflict>?>(null, plantId, reload) { value = conflicts.forPlant(plantId) }.value
    val deletions = produceState<List<DeleteConflict>?>(null, plantId, reload) { value = deletes.forPlant(plantId) }.value

    fun pick(resolve: suspend () -> Boolean) {
        if (busy) return // a second tap before the first pick is saved is dropped
        busy = true
        scope.launch {
            message = try {
                if (resolve()) null else MESSAGE_CONFLICT_GONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            busy = false
            when {
                message != null -> reload++
                plants.get(plantId) == null -> navigator.showHome()
                conflicts.forPlant(plantId).isEmpty() && deletes.forPlant(plantId).isEmpty() -> navigator.back()
                else -> reload++
            }
        }
    }

    ScreenColumn {
        Title(CONFLICT_SCREEN_TITLE)
        (plant?.name ?: deletions?.firstOrNull()?.plantName)?.let { BasicText(it, style = BodyStyle.copy(fontWeight = FontWeight.Bold)) }
        if (!list.isNullOrEmpty()) BasicText(CONFLICT_SCREEN_INTRO, style = SecondaryStyle)
        message?.let { BasicText(it, Modifier.testTag("conflict-message"), style = ErrorStyle) }
        if (list != null && deletions != null) {
            if (list.isEmpty() && deletions.isEmpty()) BasicText(CONFLICTS_NONE, Modifier.testTag("conflicts-none"), style = SecondaryStyle)
            list.forEachIndexed { index, conflict ->
                Section(conflictRecordLabel(conflict.mine))
                BasicText(
                    "이 기기 값: ${conflictValueText(conflict.mine, today.zone)}",
                    Modifier.testTag("conflict-mine-$index"),
                    style = BodyStyle,
                )
                BasicText(
                    "다른 기기 값: ${conflictValueText(conflict.theirs, today.zone)}",
                    Modifier.testTag("conflict-theirs-$index"),
                    style = BodyStyle,
                )
                ActionButton("이 기기 값 사용", "keep-mine-$index", enabled = !busy) { pick { conflicts.resolve(conflict, ConflictChoice.MINE) } }
                ActionButton("다른 기기 값 사용", "take-theirs-$index", enabled = !busy) { pick { conflicts.resolve(conflict, ConflictChoice.THEIRS) } }
            }
            deletions.forEachIndexed { index, conflict ->
                Section(deleteConflictTitle(conflict.kind))
                BasicText(deleteConflictText(conflict, today.zone), Modifier.testTag("deletion-$index"), style = BodyStyle)
                BasicText(deleteConflictHint(conflict.kind), style = SecondaryStyle)
                for ((choice, tag) in listOf(DeleteChoice.KEEP to "deletion-keep-$index", DeleteChoice.DELETE to "deletion-delete-$index")) {
                    ActionButton(deleteChoiceLabel(conflict.kind, choice), tag, enabled = !busy) {
                        pick {
                            deletes.resolve(conflict, choice)?.also { dropped -> dropped.forEach { photos.delete(it) } } != null
                        }
                    }
                }
            }
        }
        ActionButton("돌아가기", "dismiss") { navigator.back() }
    }
}

private data class GrowthFormData(val today: Long, val plant: Plant?, val record: GrowthRecord?)

/** The form's photo as one saveable string, so a pick survives rotation and process death. */
private fun encodePhoto(photo: GrowthPhoto?): String =
    photo?.let { listOf(it.id, it.sourceUri, it.mimeType ?: "", it.byteSize, it.addedAtEpochMillis).joinToString("\n") } ?: ""

private fun decodePhoto(value: String): GrowthPhoto? {
    val parts = value.split('\n')
    if (parts.size != 5) return null
    return GrowthPhoto(parts[0], parts[1], parts[2].ifEmpty { null }, parts[3].toLong(), parts[4].toLong())
}

/**
 * Write or edit a growth record: date (today by default), memo and at most one photo from the
 * system photo picker. Picking copies the photo at once (GrowthPhotos.stage); a canceled or
 * failed pick leaves date, memo and the current photo as they were. Saving keeps the copy,
 * stores record and photo metadata in one transaction, then deletes the photo the record dropped.
 */
@Composable
private fun GrowthForm(
    plantId: Long,
    recordId: String?,
    plants: PlantRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    navigator: Navigator,
) {
    val data = produceState<GrowthFormData?>(null, plantId, recordId) {
        value = GrowthFormData(clock.todayEpochDay(), plants.get(plantId), recordId?.let { growth.get(plantId, it) })
    }.value ?: return
    val saved = data.record
    if (data.plant == null || (recordId != null && saved == null)) {
        ScreenColumn {
            Title("성장 기록을 찾을 수 없어요")
            ActionButton("돌아가기", "dismiss") { navigator.back() }
        }
        return
    }
    val id by rememberSaveable { mutableStateOf(recordId ?: newId("g", clock)) }
    var date by rememberSaveable { mutableStateOf(formatEpochDay(saved?.epochDay ?: data.today)) }
    var memo by rememberSaveable { mutableStateOf(saved?.memo ?: "") }
    var photoValue by rememberSaveable { mutableStateOf(encodePhoto(saved?.photo)) }
    val photo = decodePhoto(photoValue)
    var dateError by rememberSaveable { mutableStateOf<String?>(null) }
    var memoError by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    /** Deletes the staged copy of [old] unless it is the photo the saved record already has. */
    suspend fun discardIfUnsaved(old: GrowthPhoto?) {
        if (old != null && old.id != saved?.photo?.id) photos.discardStaged(old.id)
    }

    val pick = photos.rememberPicker { uri ->
        if (uri == null) return@rememberPicker // canceled: nothing changes
        busy = true
        scope.launch {
            val result = photos.stage(uri, newId("p", clock), clock.nowMillis())
            message = pickMessage(result)
            if (result is PhotoPick.Staged) {
                discardIfUnsaved(decodePhoto(photoValue))
                photoValue = encodePhoto(result.photo)
                memoError = null
            }
            busy = false
        }
    }

    ScreenColumn {
        Title(if (saved == null) "성장 기록 쓰기" else "성장 기록 수정")
        BasicText(data.plant.name, Modifier.testTag("growth-plant"), style = BodyStyle)
        LabeledField("날짜 (연-월-일)", date, "growth-date", dateError) {
            date = it
            dateError = null
        }
        LabeledField("메모", memo, "growth-memo", memoError, singleLine = false) {
            memo = it
            memoError = null
        }
        Section("사진")
        if (photo == null) {
            BasicText("사진 없음", Modifier.testTag("growth-no-photo"), style = SecondaryStyle)
        } else {
            PhotoView(photos, photo.id, "고른 사진", "growth-form-photo")
        }
        message?.let { BasicText(it, Modifier.testTag("growth-message"), style = ErrorStyle) }
        ActionButton(if (photo == null) "사진 고르기" else "사진 바꾸기", "pick-photo", enabled = !busy) {
            if (busy) return@ActionButton
            message = null
            pick()
        }
        if (photo != null) {
            ActionButton("사진 빼기", "remove-photo", enabled = !busy) {
                if (busy) return@ActionButton
                photoValue = ""
                message = null
                scope.launch { discardIfUnsaved(photo) }
            }
        }
        ActionButton("저장", "save", enabled = !busy, primary = true) {
            if (busy) return@ActionButton // a second tap before recomposition must not save twice
            val result = parseGrowthInput(date, memo, hasPhoto = photo != null, todayEpochDay = clock.todayEpochDay())
            dateError = result.dateError
            memoError = result.memoError
            val input = result.input ?: return@ActionButton
            busy = true
            scope.launch {
                try {
                    if (photo != null && !photos.keep(photo.id)) {
                        message = MESSAGE_PHOTO_LOST
                    } else {
                        when (val stored = growth.save(id, plantId, input.epochDay, input.memo, photo, clock.nowMillis())) {
                            is GrowthSaveResult.Saved -> {
                                stored.droppedPhotoId?.let { photos.delete(it) }
                                navigator.back()
                            }
                            GrowthSaveResult.OtherPlant -> message = MESSAGE_SAVE_FAILED
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = MESSAGE_SAVE_FAILED
                }
                busy = false
            }
        }
        ActionButton("취소", "cancel", enabled = !busy) {
            if (busy) return@ActionButton
            busy = true
            scope.launch {
                discardIfUnsaved(photo)
                navigator.back()
            }
        }
    }
}

/** Device-made id: [prefix], the instant and a random part. Letters, digits and '-' only, since photo ids name files. */
private fun newId(prefix: String, clock: AppClock): String =
    "$prefix-${clock.nowMillis()}-${Random.nextLong().toULong().toString(16)}"

private class LoadedPhoto(val bitmap: ImageBitmap?)

/** Where a record stands on its way to the server; nothing when it is there or has no account. */
@Composable
private fun SyncLine(state: SyncState?, tag: String) {
    if (state == null) return
    BasicText(syncLabel(state), Modifier.testTag(tag), style = if (state == SyncState.WAITING) SecondaryStyle else ErrorStyle)
}

/**
 * Photo [photoId], or [missingMessage] while its file cannot be opened; the record stays either
 * way. Read again when [reloadKey] changes, e.g. after the file came from the server.
 */
@Composable
private fun PhotoView(
    photos: GrowthPhotos,
    photoId: String,
    description: String,
    tag: String,
    reloadKey: Int = 0,
    missingMessage: String = MESSAGE_PHOTO_MISSING,
) {
    val loaded = produceState<LoadedPhoto?>(null, photoId, reloadKey) {
        value = try {
            LoadedPhoto(photos.load(photoId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadedPhoto(null)
        }
    }.value ?: return
    val bitmap = loaded.bitmap
    if (bitmap == null) {
        BasicText(missingMessage, Modifier.testTag("$tag-missing"), style = ErrorStyle)
    } else {
        Image(bitmap, description, Modifier.size(160.dp).testTag(tag), contentScale = ContentScale.Crop)
    }
}

private fun EventEdit.key(): String = when (this) {
    is EventEdit.ChangeKind -> kind.name.lowercase()
    EventEdit.Cancel -> "cancel"
}

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier.semantics { heading() }, style = TitleStyle)
}

@Composable
private fun Section(text: String) {
    BasicText(text, Modifier.padding(top = 12.dp).semantics { heading() }, style = SectionStyle)
}

@Composable
private fun Card(
    tag: String,
    onClick: () -> Unit,
    clickLabel: String = "상세 보기",
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).border(1.dp, Outline, Shape)
            .clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
            .padding(12.dp).testTag(tag),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
internal fun ActionButton(
    text: String,
    tag: String,
    enabled: Boolean = true,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    description: String? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            .background(if (primary) Green else Color.White, Shape).border(1.dp, Green, Shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(horizontal = 8.dp, vertical = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text,
            style = TextStyle(
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = if (primary) Color.White else Green,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
internal fun LabeledField(
    label: String,
    value: String,
    tag: String,
    error: String?,
    keyboardType: KeyboardType = KeyboardType.Text,
    singleLine: Boolean = true,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(label, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                .border(if (error != null) 2.dp else 1.dp, if (error != null) ErrorColor else Outline, Shape)
                .padding(12.dp)
                .semantics {
                    contentDescription = label
                    if (error != null) error(error)
                }
                .testTag(tag),
            textStyle = BodyStyle,
            singleLine = singleLine,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboardType),
            // Masked on screen and marked as a password for accessibility services.
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        )
        error?.let { BasicText(it, Modifier.testTag("$tag-error"), style = ErrorStyle) }
    }
}
