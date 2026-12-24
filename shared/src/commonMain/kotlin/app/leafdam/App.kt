package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.chatgpt.ChatGptScreen
import app.leafdam.chatgpt.ChatGpts
import app.leafdam.chatgpt.SymptomScreen
import app.leafdam.chatgpt.readPlantRecords
import app.leafdam.data.AccountExports
import app.leafdam.data.AccountPartitions
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.exportFileName
import app.leafdam.data.syncStatuses
import app.leafdam.schedule.epochDayAt
import app.leafdam.ui.MAX_SCHEDULE_DAYS
import app.leafdam.ui.careLabel
import kotlin.time.Clock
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

const val MESSAGE_NOTIFICATIONS_BLOCKED = "물주기 알림이 꺼져 있어요. 오늘 할 일은 앱에서 확인할 수 있어요."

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

    /** Connect the active partition to a ChatGPT account (docs/chatgpt-symptom.md). */
    data object ChatGpt : Screen

    /** Ask ChatGPT about the plant's photos and records. */
    data class Symptom(val plantId: Long) : Screen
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
            Screen.ChatGpt -> "chatgpt"
            is Screen.Symptom -> "symptom:${screen.plantId}"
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
                value == "chatgpt" -> Screen.ChatGpt
                value.startsWith("detail:") && id != null -> Screen.PlantDetail(id)
                value.startsWith("edit:") && id != null -> Screen.EditPlant(id)
                value.startsWith("schedule:") && id != null -> Screen.EditSchedule(id)
                value.startsWith("event:") && id != null -> Screen.EditEvent(id)
                value.startsWith("conflicts:") && id != null -> Screen.Conflicts(id)
                value.startsWith("suggest:") && id != null -> Screen.Suggestions(id)
                value.startsWith("symptom:") && id != null -> Screen.Symptom(id)
                else -> Screen.Home
            }
        }
    }
}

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
 *
 * [chatGpts] connects the active partition to its own ChatGPT account (docs/chatgpt-symptom.md). Null hides the
 * entries on the account and plant screens.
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
    chatGpts: ChatGpts? = null,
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
    val forgetDeleted: suspend (String) -> Boolean = remember(partitions, photos, accounts, chatGpts) {
        { userId ->
            chatGpts?.forget(userId)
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
    LeafdamTheme {
        Box(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing)
                .testTag(APP_ROOT_TAG),
        ) {
            val screen = navigator.current
            if (screen == Screen.Account) {
                AccountScreen(
                    accounts, google, navigator, partitions, unsent, forgetDeleted,
                    exports, exportFileName(LocalDate.fromEpochDays(today.epochDay)), showChatGpt = chatGpts != null,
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
                        unsent, clock, showSymptom = chatGpts != null,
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
                    Screen.ChatGpt -> partition?.let { owner -> chatGpts?.of(owner) }?.let { ChatGptScreen(it, navigator) }
                    is Screen.Symptom -> partition?.let { owner -> chatGpts?.of(owner) }?.let { chatGpt ->
                        SymptomScreen(
                            screen.plantId, chatGpt,
                            readRecords = { readPlantRecords(screen.plantId, plants, schedules, watering, care, growth) },
                            growth, photos, clock, refreshKey, today, navigator,
                        )
                    }
                    Screen.Account -> Unit
                }
            }
        }
    }
}
