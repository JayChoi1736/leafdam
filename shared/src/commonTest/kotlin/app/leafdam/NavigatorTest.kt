package app.leafdam

import androidx.compose.runtime.saveable.SaverScope
import app.leafdam.data.CareType
import app.leafdam.ui.RecordKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NavigatorTest {
    /** The screens from the one on top of [tab] down to its root. */
    private fun Navigator.wayFrom(tab: Tab): List<Visit> {
        select(tab)
        return buildList {
            add(current)
            while (current.depth > 0) {
                back()
                add(current)
            }
        }
    }

    private fun save(navigator: Navigator): Any = assertNotNull(with(Navigator.Saver) { SaverScope { true }.save(navigator) })

    private fun restore(saved: Any): Navigator = assertNotNull(Navigator.Saver.restore(saved))

    private fun assertFresh(navigator: Navigator, message: String) {
        assertEquals(Tab.TODAY, navigator.tab, message)
        assertEquals(Tab.entries.size, navigator.visitIds.size, message)
        Tab.entries.forEach { assertEquals(it.root, navigator.rootOf(it).screen, message) }
    }

    @Test
    fun theAppStartsOnTodayWithNoWayBack() {
        val navigator = Navigator()
        assertFresh(navigator, "at start")
        assertEquals(Visit(navigator.rootOf(Tab.TODAY).id, Screen.Today, 0), navigator.current)
        assertFalse(navigator.canGoBack)
        assertFalse(navigator.back())
    }

    @Test
    fun backLeadsThroughTheTabToItsRootThenToTodayThenOut() {
        val navigator = Navigator()
        navigator.select(Tab.PLANTS)
        navigator.open(Screen.PlantDetail(1))
        navigator.open(Screen.EditPlant(1))
        assertEquals(2, navigator.current.depth)

        assertTrue(navigator.back())
        assertEquals(Screen.PlantDetail(1), navigator.current.screen)
        assertTrue(navigator.back())
        assertEquals(navigator.rootOf(Tab.PLANTS), navigator.current)
        assertTrue(navigator.canGoBack)
        assertTrue(navigator.back())
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.current)
        assertFalse(navigator.canGoBack)
        assertFalse(navigator.back())
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.current)
    }

    @Test
    fun eachTabKeepsItsOwnWay() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        val onToday = navigator.current
        navigator.select(Tab.PLANTS)
        assertEquals(navigator.rootOf(Tab.PLANTS), navigator.current)
        navigator.open(Screen.PlantDetail(2))
        val onPlants = navigator.current

        navigator.select(Tab.TODAY)
        assertEquals(onToday, navigator.current)
        navigator.select(Tab.PLANTS)
        assertEquals(onPlants, navigator.current)

        navigator.back()
        assertEquals(navigator.rootOf(Tab.PLANTS), navigator.current)
        assertFalse(onPlants.id in navigator.visitIds)
        navigator.select(Tab.TODAY)
        assertEquals(onToday, navigator.current)
    }

    @Test
    fun everyVisitHasItsOwnId() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        val first = navigator.current.id
        navigator.back()
        navigator.open(Screen.PlantDetail(1))
        assertTrue(navigator.current.id > first)
    }

    @Test
    fun aSheetLeavesThePageItWasOpenedFromInSight() {
        val navigator = Navigator()
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.page)
        navigator.select(Tab.PLANTS)
        navigator.open(Screen.PlantDetail(1))
        val detail = navigator.current
        assertEquals(detail, navigator.page)

        listOf(Screen.EditSchedule(1), Screen.EditCareSchedule(1, CareType.REPOTTING)).forEach { sheet ->
            navigator.open(sheet)
            assertEquals(sheet, navigator.current.screen)
            assertEquals(detail, navigator.page)
            assertTrue(navigator.back())
            assertEquals(detail, navigator.current)
            assertEquals(detail, navigator.page)
        }

        navigator.open(Screen.EditPlant(1))
        assertEquals(Screen.EditPlant(1), navigator.page.screen)
    }

    @Test
    fun aReplacedScreenIsOffTheWayBack() {
        val navigator = Navigator()
        navigator.select(Tab.PLANTS)
        navigator.open(Screen.PlantDetail(1))
        val below = navigator.current
        navigator.open(Screen.AddPlant)
        val form = navigator.current

        navigator.replace(Screen.PlantDetail(2))
        assertEquals(Screen.PlantDetail(2), navigator.current.screen)
        assertEquals(2, navigator.current.depth)
        assertTrue(navigator.current.id > form.id)
        assertFalse(form.id in navigator.visitIds)

        assertTrue(navigator.back())
        assertEquals(below, navigator.current)
    }

    @Test
    fun showPlantsEmptiesEveryWay() {
        val navigator = Navigator()
        val roots = Tab.entries.map(navigator::rootOf)
        navigator.open(Screen.PlantDetail(1))
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Account)
        navigator.select(Tab.PLANTS)
        navigator.open(Screen.PlantDetail(1))
        navigator.open(Screen.Conflicts(1))
        navigator.select(Tab.TODAY)

        navigator.showPlants()
        assertEquals(Tab.PLANTS, navigator.tab)
        assertEquals(roots, Tab.entries.map(navigator::rootOf))
        assertEquals(roots.map { it.id }.toSet(), navigator.visitIds)
        assertEquals(navigator.rootOf(Tab.PLANTS), navigator.current)
    }

    @Test
    fun startingOverKeepsNoVisit() {
        val navigator = Navigator()
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Account) // not the screen that is open
        navigator.select(Tab.PLANTS)
        navigator.open(Screen.PlantDetail(1))
        val before = navigator.visitIds

        navigator.startOver()
        assertFresh(navigator, "after starting over")
        assertEquals(emptySet(), navigator.visitIds intersect before)
        assertFalse(navigator.back())
    }

    @Test
    fun startingOverStaysInTheSettingsWhichShowNoRecord() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        navigator.select(Tab.SETTINGS)
        val before = navigator.visitIds

        navigator.startOver()
        assertEquals(navigator.rootOf(Tab.SETTINGS), navigator.current)
        assertEquals(emptySet(), navigator.visitIds intersect before)
        assertTrue(navigator.back())
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.current)
    }

    @Test
    fun startingOverKeepsTheOpenAccountScreenAlone() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Account)
        val account = navigator.current
        val before = navigator.visitIds

        navigator.startOver()
        assertEquals(Tab.SETTINGS, navigator.tab)
        assertEquals(account, navigator.current)
        assertEquals(setOf(account.id), navigator.visitIds intersect before)
        assertEquals(Tab.entries.size + 1, navigator.visitIds.size)
        assertTrue(navigator.back())
        assertEquals(navigator.rootOf(Tab.SETTINGS), navigator.current)
        assertTrue(navigator.back())
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.current)
        assertFalse(navigator.back())
    }

    /** Signing in from the backup page leads back to it; the page with plants' names on it does not stay. */
    @Test
    fun startingOverKeepsTheOpenPagesThatShowNoRecord() {
        val navigator = Navigator()
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Sync)
        navigator.open(Screen.Backup)
        navigator.open(Screen.Account)
        val account = navigator.current

        navigator.startOver()
        assertEquals(account.id, navigator.current.id)
        assertEquals(listOf(Screen.Account, Screen.Backup, Screen.Settings), navigator.wayFrom(Tab.SETTINGS).map { it.screen })

        navigator.open(Screen.Backup)
        navigator.open(Screen.Sync)
        navigator.startOver()
        assertEquals(navigator.rootOf(Tab.SETTINGS), navigator.current)
    }

    @Test
    fun backToRootLeavesTheOtherTabsAlone() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Account)
        navigator.open(Screen.Withdraw)

        ScreenNavigator(navigator, navigator.rootOf(Tab.SETTINGS)).backToRoot() // not the screen on top
        assertEquals(Screen.Withdraw, navigator.current.screen)
        ScreenNavigator(navigator, navigator.current).backToRoot()
        assertEquals(navigator.rootOf(Tab.SETTINGS), navigator.current)
        navigator.select(Tab.TODAY)
        assertEquals(Screen.PlantDetail(1), navigator.current.screen)
    }

    @Test
    fun everyScreenComesBackFromSavedState() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(3))
        navigator.select(Tab.SETTINGS)
        navigator.open(Screen.Account)
        navigator.select(Tab.PLANTS)
        val screens = listOf(
            Screen.AddPlant,
            Screen.PlantDetail(1),
            Screen.EditPlant(2),
            Screen.EditSchedule(3),
            Screen.EditCareSchedule(4, CareType.FERTILIZING),
            Screen.EditCareSchedule(5, CareType.REPOTTING),
            Screen.EditEvent(6),
            Screen.EditGrowth(7, null),
            Screen.EditGrowth(8, "g-1799708700000-ab12"),
            Screen.EditGrowth(9, "a:b|c"),
            Screen.Conflicts(10),
            Screen.Suggestions(Long.MAX_VALUE),
            Screen.History(11),
            Screen.History(12, RecordKind.WATERING),
            Screen.History(13, RecordKind.FERTILIZING),
            Screen.History(14, RecordKind.REPOTTING),
            Screen.History(15, RecordKind.GROWTH),
            Screen.GrowthPhoto(16, "g-1799708700000-ab12"),
            Screen.GrowthPhoto(17, "a:b|c"),
            Screen.Account,
            Screen.Withdraw,
            Screen.Sync,
            Screen.Notifications,
            Screen.Backup,
            Screen.About,
            Screen.Licenses,
        )
        screens.forEach(navigator::open)

        val restored = restore(save(navigator))
        assertEquals(Tab.PLANTS, restored.tab)
        assertEquals(navigator.current, restored.current)
        assertEquals(navigator.visitIds, restored.visitIds)
        val plants = restored.wayFrom(Tab.PLANTS)
        assertEquals(listOf(Screen.Plants) + screens, plants.map { it.screen }.reversed())
        assertEquals(navigator.wayFrom(Tab.PLANTS), plants)
        assertEquals(navigator.wayFrom(Tab.TODAY), restored.wayFrom(Tab.TODAY))
        assertEquals(navigator.wayFrom(Tab.SETTINGS), restored.wayFrom(Tab.SETTINGS))
    }

    @Test
    fun aSheetComesBackOverItsPageFromSavedState() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        val detail = navigator.current
        navigator.open(Screen.EditSchedule(1))
        val sheet = navigator.current

        val restored = restore(save(navigator))
        assertEquals(sheet, restored.current)
        assertEquals(detail, restored.page)
        assertTrue(restored.back())
        assertEquals(detail, restored.current)
        assertEquals(detail, restored.page)
    }

    @Test
    fun aRestoredNavigatorUsesNoIdAgain() {
        val navigator = Navigator()
        navigator.open(Screen.PlantDetail(1))
        val used = navigator.current.id
        navigator.back()
        val restored = restore(save(navigator))
        restored.open(Screen.PlantDetail(1))
        assertTrue(restored.current.id > used)
    }

    @Test
    fun aDamagedSavedListGivesAFreshNavigator() {
        val good = listOf("PLANTS", "4", "TODAY|1|today", "PLANTS|2|plants", "PLANTS|4|detail:1", "SETTINGS|3|settings")
        assertEquals(Visit(4, Screen.PlantDetail(1), 1), restore(good).current)
        val damaged = mapOf(
            "nothing" to emptyList(),
            "only a tab" to good.take(1),
            "an unknown tab" to listOf("HOME") + good.drop(1),
            "no last id" to listOf("PLANTS", "x") + good.drop(2),
            "no visits" to good.take(2),
            "a tab without a way" to good.dropLast(1),
            "a way without its root" to good - "PLANTS|2|plants",
            "an unknown screen" to good + "PLANTS|5|garden:1",
            "a screen without its plant" to good + "PLANTS|5|detail",
            "an unknown kind of care" to good + "PLANTS|5|care-schedule:1:PRUNING",
        )
        damaged.forEach { (what, saved) -> assertFresh(restore(saved), what) }
    }

    @Test
    fun aSavedVisitThatCannotBeReadGivesAFreshNavigator() {
        val good = listOf("PLANTS", "3", "TODAY|1|today", "PLANTS|2|plants", "SETTINGS|3|settings")
        listOf("PLANTS|x|detail:1", "PLANTS|4", "PLANTS", "").forEach { assertFresh(restore(good + it), "'$it'") }
    }

    @Test
    fun aScreenOpensOrLeavesOnceUntilItIsOnTopAgain() {
        val navigator = Navigator()
        navigator.select(Tab.PLANTS)
        val plants = ScreenNavigator(navigator, navigator.current)
        plants.open(Screen.PlantDetail(1))
        val opened = navigator.current
        plants.open(Screen.PlantDetail(2))
        plants.back()
        plants.showPlants()
        assertEquals(opened, navigator.current)

        val detail = ScreenNavigator(navigator, opened)
        detail.back()
        detail.back()
        detail.open(Screen.EditPlant(1))
        assertEquals(navigator.rootOf(Tab.PLANTS), navigator.current)

        plants.open(Screen.PlantDetail(2))
        assertEquals(Screen.PlantDetail(2), navigator.current.screen)
    }

    @Test
    fun aScreenThatIsNotOnTopReplacesNothing() {
        val navigator = Navigator()
        navigator.open(Screen.AddPlant)
        val form = ScreenNavigator(navigator, navigator.current)
        form.replace(Screen.PlantDetail(1))
        val detail = navigator.current
        assertEquals(Screen.PlantDetail(1), detail.screen)

        form.replace(Screen.PlantDetail(2))
        assertEquals(detail, navigator.current)
        navigator.back()
        form.replace(Screen.PlantDetail(2))
        assertEquals(navigator.rootOf(Tab.TODAY), navigator.current)
    }
}
