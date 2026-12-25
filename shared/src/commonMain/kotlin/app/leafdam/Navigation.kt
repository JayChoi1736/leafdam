package app.leafdam

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import app.leafdam.data.CareType
import app.leafdam.ui.RecordKind

enum class Tab(val root: Screen) {
    TODAY(Screen.Today),
    PLANTS(Screen.Plants),
    SETTINGS(Screen.Settings),
}

sealed interface Screen {
    data object Today : Screen
    data object Plants : Screen
    data object Settings : Screen
    data object AddPlant : Screen
    data class PlantDetail(val plantId: Long) : Screen
    data class EditPlant(val plantId: Long) : Screen
    data class EditSchedule(val plantId: Long) : SheetScreen

    /** Set or change the plant's fertilizing or repotting schedule. */
    data class EditCareSchedule(val plantId: Long, val type: CareType) : SheetScreen

    /** Correct or cancel the plant's latest editable watering event. */
    data class EditEvent(val plantId: Long) : Screen

    /** Write a growth record of the plant, or edit its record [recordId]. */
    data class EditGrowth(val plantId: Long, val recordId: String?) : Screen

    /** Everything recorded about the plant, only [kind] at first; null shows all kinds. */
    data class History(val plantId: Long, val kind: RecordKind? = null) : Screen

    /** The photo of growth record [recordId] across the screen. */
    data class GrowthPhoto(val plantId: Long, val recordId: String) : Screen

    /** Pick one of the two values of each record of the plant that conflicts with another device's change (CF-1). */
    data class Conflicts(val plantId: Long) : Screen

    /** Rule-based cycle suggestions for the plant's watering, fertilizing and repotting schedules. */
    data class Suggestions(val plantId: Long) : Screen

    /** Sign in, sign up, sign out or sign in again after the session ended. */
    data object Account : SettingsPage

    /** Deletes the signed-in account after it was confirmed once more who asks (docs/withdrawal.md). */
    data object Withdraw : SettingsPage

    /** What the account has not sent yet and which records wait for the user. Names plants, so it is no [SettingsPage]. */
    data object Sync : Screen
    data object Notifications : SettingsPage
    data object Backup : SettingsPage
    data object About : SettingsPage
    data object Licenses : SettingsPage
}

/** A screen that is a sheet: the page it was opened from stays in sight behind it. */
sealed interface SheetScreen : Screen

/**
 * A page of the settings that shows none of the records, so it stays open when they switch to
 * another account's ([Navigator.startOver]).
 */
sealed interface SettingsPage : Screen

/**
 * One visit to a screen. [id] is never used twice, so what a screen keeps (scroll position, draft)
 * belongs to this visit alone. [depth] is 0 for a tab's root.
 */
data class Visit(val id: Int, val screen: Screen, val depth: Int)

/**
 * The open tab and the way back in each of them. Survives configuration changes and process death
 * through [Saver]. Back leads through the tab to its root, from there to 오늘, and then out of the app.
 */
class Navigator private constructor(tab: Tab, ways: Map<Tab, List<Visit>>, private var lastId: Int) {
    constructor() : this(Tab.TODAY, emptyMap(), 0) {
        startOver()
    }

    var tab by mutableStateOf(tab)
        private set
    private var ways by mutableStateOf(ways)

    val current: Visit get() = ways.getValue(tab).last()
    val canGoBack: Boolean get() = current.depth > 0 || tab != Tab.TODAY

    /** What fills the window: [current], or the page behind it while that is a sheet. */
    val page: Visit get() = ways.getValue(tab).last { it.screen !is SheetScreen }

    val visitIds: Set<Int> get() = ways.values.flatten().mapTo(mutableSetOf()) { it.id }

    fun rootOf(tab: Tab): Visit = ways.getValue(tab).first()

    fun select(tab: Tab) {
        this.tab = tab
    }

    fun open(screen: Screen) {
        ways = ways + (tab to ways.getValue(tab) + visit(screen, current.depth + 1))
    }

    /** Opens [screen] in place of the one on top, which no way back leads to any more. */
    fun replace(screen: Screen) {
        check(current.depth > 0) { "A tab's root stays" }
        ways = ways + (tab to ways.getValue(tab).dropLast(1) + visit(screen, current.depth))
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        if (current.depth > 0) ways = ways + (tab to ways.getValue(tab).dropLast(1)) else tab = Tab.TODAY
        return true
    }

    /** To the plant list, after the plant on screen is gone; no way back may lead to it. */
    fun showPlants() {
        ways = ways.mapValues { (_, way) -> way.take(1) }
        tab = Tab.PLANTS
    }

    /** Out of every screen above the open tab's root. */
    fun backToRoot() {
        ways = ways + (tab to ways.getValue(tab).take(1))
    }

    /**
     * Another partition's records are shown now: nothing any screen kept may be seen again (ACC-03,
     * ACC-05). The app goes to 오늘, but stays where no record is shown: in the settings and on the
     * open [SettingsPage]s, such as the account screen, which says how signing in or out went.
     */
    fun startOver() {
        val open = ways[tab].orEmpty().takeLastWhile { it.screen is SettingsPage }
        ways = Tab.entries.associateWith { listOf(visit(it.root, 0)) }
        if (open.isNotEmpty()) {
            ways = ways + (tab to ways.getValue(tab) + open.mapIndexed { index, visit -> visit.copy(depth = index + 1) })
        } else if (tab != Tab.SETTINGS) {
            tab = Tab.TODAY
        }
    }

    private fun visit(screen: Screen, depth: Int) = Visit(++lastId, screen, depth)

    companion object {
        val Saver = listSaver<Navigator, String>(
            save = { navigator ->
                listOf(navigator.tab.name, navigator.lastId.toString()) +
                    navigator.ways.flatMap { (tab, way) -> way.map { "${tab.name}|${it.id}|${encode(it.screen)}" } }
            },
            restore = { saved -> restore(saved) ?: Navigator() },
        )

        private fun restore(saved: List<String>): Navigator? {
            val tab = Tab.entries.firstOrNull { it.name == saved.getOrNull(0) } ?: return null
            val lastId = saved.getOrNull(1)?.toIntOrNull() ?: return null
            val visits = saved.drop(2).map { line ->
                val parts = line.split('|', limit = 3)
                val screen = parts.getOrNull(2)?.let(::decode) ?: return null
                parts[0] to ((parts[1].toIntOrNull() ?: return null) to screen)
            }.groupBy({ it.first }, { it.second })
            val ways = Tab.entries.associateWith { place ->
                visits[place.name].orEmpty().mapIndexed { depth, (id, screen) -> Visit(id, screen, depth) }
            }
            return if (ways.any { (place, way) -> way.firstOrNull()?.screen != place.root }) null else Navigator(tab, ways, lastId)
        }

        private fun encode(screen: Screen): String = when (screen) {
            Screen.Today -> "today"
            Screen.Plants -> "plants"
            Screen.Settings -> "settings"
            Screen.AddPlant -> "add"
            is Screen.PlantDetail -> "detail:${screen.plantId}"
            is Screen.EditPlant -> "edit:${screen.plantId}"
            is Screen.EditSchedule -> "schedule:${screen.plantId}"
            is Screen.EditCareSchedule -> "care-schedule:${screen.plantId}:${screen.type.name}"
            is Screen.EditEvent -> "event:${screen.plantId}"
            is Screen.EditGrowth -> "growth:${screen.plantId}" + (screen.recordId?.let { ":$it" } ?: "")
            is Screen.History -> "history:${screen.plantId}" + (screen.kind?.let { ":${it.name}" } ?: "")
            is Screen.GrowthPhoto -> "photo:${screen.plantId}:${screen.recordId}"
            is Screen.Conflicts -> "conflicts:${screen.plantId}"
            is Screen.Suggestions -> "suggest:${screen.plantId}"
            Screen.Account -> "account"
            Screen.Withdraw -> "withdraw"
            Screen.Sync -> "sync"
            Screen.Notifications -> "notifications"
            Screen.Backup -> "backup"
            Screen.About -> "about"
            Screen.Licenses -> "licenses"
        }

        private fun decode(value: String): Screen? {
            val parts = value.split(':', limit = 3)
            val detail = parts.getOrNull(2)
            when (parts[0]) {
                "today" -> return Screen.Today
                "plants" -> return Screen.Plants
                "settings" -> return Screen.Settings
                "add" -> return Screen.AddPlant
                "account" -> return Screen.Account
                "withdraw" -> return Screen.Withdraw
                "sync" -> return Screen.Sync
                "notifications" -> return Screen.Notifications
                "backup" -> return Screen.Backup
                "about" -> return Screen.About
                "licenses" -> return Screen.Licenses
            }
            val plantId = parts.getOrNull(1)?.toLongOrNull() ?: return null
            return when (parts[0]) {
                "detail" -> Screen.PlantDetail(plantId)
                "edit" -> Screen.EditPlant(plantId)
                "schedule" -> Screen.EditSchedule(plantId)
                "care-schedule" -> CareType.entries.firstOrNull { it.name == detail }?.let { Screen.EditCareSchedule(plantId, it) }
                "event" -> Screen.EditEvent(plantId)
                "growth" -> Screen.EditGrowth(plantId, detail)
                "history" -> Screen.History(plantId, RecordKind.entries.firstOrNull { it.name == detail })
                "photo" -> detail?.let { Screen.GrowthPhoto(plantId, it) }
                "conflicts" -> Screen.Conflicts(plantId)
                "suggest" -> Screen.Suggestions(plantId)
                else -> null
            }
        }
    }
}

/**
 * What the screen of one [visit] may do with the way back. Nothing happens once that screen is no
 * longer the one on top, so a double tap opens or leaves once, and a save that ends late does not
 * close another screen.
 */
internal class ScreenNavigator(private val navigator: Navigator, private val visit: Visit) {
    private val onTop get() = navigator.current.id == visit.id

    fun open(screen: Screen) {
        if (onTop) navigator.open(screen)
    }

    fun replace(screen: Screen) {
        if (onTop) navigator.replace(screen)
    }

    fun back() {
        if (onTop) navigator.back()
    }

    fun backToRoot() {
        if (onTop) navigator.backToRoot()
    }

    fun showPlants() {
        if (onTop) navigator.showPlants()
    }
}
