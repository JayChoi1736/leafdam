package app.leafdam

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.data.AccountExports
import app.leafdam.data.AccountPartitions
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Partition
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.exportFileName
import app.leafdam.data.syncStatuses
import app.leafdam.data.write
import app.leafdam.design.BackHandler
import app.leafdam.design.LeafdamTheme
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.Motion
import app.leafdam.design.TabBar
import app.leafdam.design.TabItem
import app.leafdam.design.ThemeSetting
import app.leafdam.design.Undo
import app.leafdam.design.WhileOnTop
import app.leafdam.design.rememberSnackbars
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_plants
import app.leafdam.resources.leafdam_ic_settings
import app.leafdam.resources.leafdam_ic_today
import app.leafdam.schedule.epochDayAt
import app.leafdam.ui.MESSAGE_UNDONE
import app.leafdam.ui.WATERING_INTERVALS
import app.leafdam.ui.careIntervals
import app.leafdam.ui.editMessage
import kotlin.time.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.jetbrains.compose.resources.DrawableResource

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

const val TITLE_NOTIFICATIONS_BLOCKED = "물주기 알림이 꺼져 있어요"

/**
 * Watering reminders as the screens see them (NP-1); the activity owns the Android side.
 * [blocked]: reminders cannot be shown now (permission denied or notifications turned off), so today's
 * list shows a notice with [onOpenSettings]. [onScheduleSaved] runs after a schedule is saved; the
 * activity asks for the notification permission on the first save. [settingsMissing]: the device could
 * not open the settings when last asked.
 */
class NotificationUi(
    val blocked: Boolean,
    val onOpenSettings: () -> Unit,
    val onScheduleSaved: () -> Unit,
    val settingsMissing: Boolean = false,
) {
    companion object {
        val None = NotificationUi(blocked = false, onOpenSettings = {}, onScheduleSaved = {})
    }
}

/**
 * The app: 오늘, 내 식물 and 설정 at the bottom, each with its own way back, and the screens they
 * lead to (docs/design.md). Every screen reloads from [database] when it opens and whenever
 * [refreshKey] changes (the activity bumps it on each resume). Today's list, overdue marks and
 * relative due dates follow [today], which the activity keeps current from [todayUpdates], so they
 * change at once when midnight passes or the zone changes while a screen stays open (WD-7).
 *
 * [accounts] is null when no server is configured; the account entry is then hidden and the app
 * works with local records only. [google] is null when no Google web client ID is configured, which
 * hides the Google button (docs/auth-client.md).
 *
 * Every screen but the [SettingsPage]s shows the active partition's records (docs/account-partition.md).
 * When it switches, those screens start over from 오늘 with nothing kept from the last partition.
 * [unsent] counts and sends an account's waiting changes before it signs out (CF-5). Records the
 * server has not confirmed yet say so under them, and the line goes away once they are sent
 * (docs/sync-push.md).
 *
 * [exports] saves the signed-in account's records as one ZIP where the user picks
 * (docs/export-format.md); the backup page suggests a file name with [today]'s date. Null hides it.
 * [version] is the installed app's.
 */
@Composable
fun App(
    database: LeafdamDatabase,
    photos: GrowthPhotos,
    navigator: Navigator,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    theme: ThemeSetting,
    recentPlaces: RecentPlaces,
    notifications: NotificationUi = NotificationUi.None,
    accounts: Accounts? = null,
    google: GoogleIdTokens? = null,
    unsent: UnsentChanges = UnsentChanges.None,
    exports: AccountExports? = null,
    version: String = "",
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
    val overviews = remember(database, unsent, partition) { SyncOverviews(plants, conflicts, deletes, unsent) }
    // What has not reached the server, live: a label leaves the screen as soon as its change is sent.
    val sync by remember(database) { database.syncStatuses() }.collectAsState(initial = SyncStatuses.None)
    var changes by remember { mutableIntStateOf(0) }
    val reloadKey = refreshKey + changes
    val snackbars = rememberSnackbars(clock.nowMillis) { undo ->
        val now = clock.nowMillis()
        val problem = messageOf {
            editMessage(
                when (undo.kind) {
                    Undo.Kind.WATERING -> watering.cancel(undo.recordId, now)
                    Undo.Kind.CARE -> care.cancel(undo.recordId, now)
                },
            )
        }
        changes++
        problem?.text ?: MESSAGE_UNDONE
    }
    // Saved with the screens it belongs to: the records may switch while the activity is made anew.
    var shownPartition by rememberSaveable(stateSaver = PartitionSaver) { mutableStateOf(null) }
    LaunchedEffect(partition) {
        val now = partition ?: return@LaunchedEffect
        if (shownPartition != null && shownPartition != now) {
            navigator.startOver()
            snackbars.dropRecords()
        }
        shownPartition = now
    }

    @Composable
    fun ScreenOf(visit: Visit) {
        // A switch reached the screen: nothing of the last partition's screens is drawn again.
        if (visit.screen !is SettingsPage && partition != null && shownPartition != null && partition != shownPartition) return
        val way = remember(navigator, visit.id) { ScreenNavigator(navigator, visit) }
        when (val screen = visit.screen) {
            Screen.Today -> TodayScreen(
                plants, schedules, watering, care, growth, conflicts, deletes, photos, clock, reloadKey, today, way, sync,
                notifications, accounts, forgetDeleted, onChanged = { changes++ },
            )
            Screen.Plants -> PlantsScreen(plants, schedules, growth, deletes, photos, reloadKey, today, way, sync)
            Screen.Settings -> SettingsScreen(accounts, notifications, theme, way, overviews, sync, canBackUp = exports != null, forgetDeleted)
            Screen.AddPlant -> AddPlantForm(
                plants, recentPlaces, growth, photos,
                save = { plant, watering ->
                    // Both or neither: a retry must not leave a second plant behind.
                    database.write {
                        plants.add(plant.name, plant.location).also {
                            if (watering != null) schedules.save(WateringSchedule(it.id, watering.intervalDays, watering.nextDueEpochDay))
                        }
                    }
                },
                clock, today, way, notifications.onScheduleSaved,
            )
            is Screen.PlantDetail -> PlantDetailScreen(
                screen.plantId, plants, schedules, watering, care, growth, conflicts, deletes, photos, reloadKey, today, way, sync, unsent,
                onlyHere = partition == Partition.Guest,
            )
            is Screen.EditPlant -> EditPlantForm(screen.plantId, plants, recentPlaces, way)
            is Screen.EditSchedule -> ScheduleForm(
                screen.plantId,
                WATERING_INTERVALS,
                load = {
                    val saved = schedules.scheduleFor(screen.plantId)
                    ScheduleFormData(plants.get(screen.plantId), saved?.intervalDays, saved?.nextDueEpochDay)
                },
                save = { interval, nextDue ->
                    schedules.save(WateringSchedule(screen.plantId, interval, nextDue))
                    changes++ // the plant is still on screen behind the sheet
                },
                clock, today, way, notifications.onScheduleSaved,
            )
            // No reminders for these yet: today's list shows them (docs/care-schedules.md).
            is Screen.EditCareSchedule -> ScheduleForm(
                screen.plantId,
                careIntervals(screen.type),
                load = {
                    val saved = care.scheduleFor(screen.plantId, screen.type)
                    ScheduleFormData(plants.get(screen.plantId), saved?.intervalDays, saved?.nextDueEpochDay)
                },
                save = { interval, nextDue ->
                    care.saveSchedule(CareSchedule(screen.plantId, screen.type, interval, nextDue))
                    changes++
                },
                clock, today, way, onSaved = {},
            )
            is Screen.EditEvent -> EditEventScreen(screen.plantId, plants, schedules, watering, clock, today, way)
            is Screen.EditGrowth -> GrowthForm(screen.plantId, screen.recordId, plants, growth, photos, clock, today, way)
            is Screen.History -> PlantHistoryScreen(
                screen.plantId, screen.kind, plants, schedules, watering, care, growth, photos, reloadKey, today, way, sync, unsent, clock,
                onlyHere = partition == Partition.Guest,
            )
            is Screen.GrowthPhoto -> GrowthPhotoScreen(screen.plantId, screen.recordId, plants, growth, photos, reloadKey, today, way, sync)
            is Screen.Conflicts -> ConflictScreen(screen.plantId, plants, growth, conflicts, deletes, photos, today, way)
            is Screen.Suggestions -> SuggestionScreen(screen.plantId, plants, schedules, watering, care, growth, photos, reloadKey, today, way)
            Screen.Account -> AccountScreen(
                accounts, google, way, partitions, unsent, overviews, sync, canBackUp = exports != null, forgetDeleted,
            )
            Screen.Withdraw -> WithdrawScreen(accounts, google, way, forgetDeleted)
            Screen.Sync -> SyncScreen(accounts, overviews, growth, photos, sync, reloadKey, way)
            Screen.Notifications -> NotificationsScreen(notifications, way)
            Screen.Backup -> BackupScreen(accounts, exports, exportFileName(LocalDate.fromEpochDays(today.epochDay)), overviews, sync, way)
            Screen.About -> AboutScreen(version, way)
            Screen.Licenses -> LicensesScreen(way)
        }
    }

    LeafdamTheme(theme.isDark()) {
        CompositionLocalProvider(LocalSnackbars provides snackbars) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).testTag(APP_ROOT_TAG)) {
                NavigationHost(navigator) { ScreenOf(it) }
            }
        }
    }
}

private val PartitionSaver = listSaver<Partition?, String>(
    save = { partition ->
        when (partition) {
            null -> emptyList()
            Partition.Guest -> listOf("")
            is Partition.Account -> listOf(partition.userId)
        }
    },
    restore = { saved -> saved.firstOrNull()?.let { if (it.isEmpty()) Partition.Guest else Partition.Account(it) } },
)

private fun tabLabel(tab: Tab): String = when (tab) {
    Tab.TODAY -> "오늘"
    Tab.PLANTS -> "내 식물"
    Tab.SETTINGS -> "설정"
}

private fun tabIcon(tab: Tab): DrawableResource = when (tab) {
    Tab.TODAY -> Res.drawable.leafdam_ic_today
    Tab.PLANTS -> Res.drawable.leafdam_ic_plants
    Tab.SETTINGS -> Res.drawable.leafdam_ic_settings
}

/**
 * Draws where [navigator] is: a tab's root over the tab bar, or a screen above it without one, and a
 * sheet over either. What a screen keeps stays with its visit until that is off every way back.
 */
@Composable
private fun NavigationHost(navigator: Navigator, screen: @Composable (Visit) -> Unit) {
    val kept = rememberSaveableStateHolder()
    val visits = navigator.visitIds
    var known by remember { mutableStateOf(visits) }
    LaunchedEffect(visits) {
        (known - visits).forEach(kept::removeState)
        known = visits
    }
    BackHandler(enabled = navigator.canGoBack) { navigator.back() }
    val distance = with(LocalDensity.current) { Motion.slide.roundToPx() }
    val page = navigator.page
    AnimatedContent(
        page,
        Modifier.fillMaxSize(),
        transitionSpec = {
            val anotherPartitionsRoot = targetState.depth == 0 && targetState.id > initialState.id
            val replaced = targetState.depth == initialState.depth && targetState.id > initialState.id
            when {
                anotherPartitionsRoot -> EnterTransition.None togetherWith ExitTransition.None
                targetState.depth > initialState.depth || replaced -> slide(distance)
                else -> slide(-distance)
            }
        },
        contentKey = { if (it.depth == 0) ROOTS else it.id },
    ) { visit ->
        WhileOnTop {
            if (visit.depth > 0) {
                kept.SaveableStateProvider(visit.id) { screen(visit) }
            } else {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
                        key(navigator.rootOf(Tab.TODAY).id) {
                            AnimatedContent(visit, transitionSpec = { fadeIn(tween(Motion.CONTENT)) togetherWith fadeOut(tween(Motion.CONTENT)) }, contentKey = { it.id }) { root ->
                                WhileOnTop { kept.SaveableStateProvider(root.id) { screen(root) } }
                            }
                        }
                    }
                    TabBar(
                        Tab.entries.map { tab ->
                            TabItem(tabIcon(tab), tabLabel(tab), "tab-${tab.name.lowercase()}", tab.root == visit.screen) { navigator.select(tab) }
                        },
                    )
                }
            }
        }
    }
    val sheet = navigator.current.takeIf { it != page } ?: return
    kept.SaveableStateProvider(sheet.id) { screen(sheet) }
}

private const val ROOTS = "roots"

internal fun slide(offset: Int): ContentTransform =
    fadeIn(tween(Motion.CONTENT)) + slideInHorizontally(tween(Motion.CONTENT)) { offset } togetherWith fadeOut(tween(Motion.CONTENT))
