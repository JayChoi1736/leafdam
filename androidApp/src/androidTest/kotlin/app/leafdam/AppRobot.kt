package app.leafdam

import android.accessibilityservice.AccessibilityService
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.room.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.data.AccountPartitions
import app.leafdam.data.Partition
import app.leafdam.ui.signInEntry
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import org.junit.Assert.assertEquals

// How a person uses the app, for every test class that drives the real activity.
//
// Each of them takes `createEmptyComposeRule` from `androidx.compose.ui.test.junit4.v2`, which goes on with a
// screen's coroutines on the main thread. The rule of the same name in `junit4` can go on with them on the worker
// thread that answered (a read, a write, a sign-in). What it draws there meets the main thread now and then:
// "performMeasureAndLayout called during measure layout" or CalledFromWrongThreadException in a test that passes
// alone. The v2 rule queues them until the test next uses Compose, so wait for what the screen shows, not by time.

/** The longest a screen may take under a busy host; a test that passes never waits this long. */
private const val WAIT_MILLIS = 20_000L

/** The texts the nodes tagged [tag] show now, those inside a card included. */
internal fun ComposeTestRule.textsOf(tag: String): List<String> =
    onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.allTexts() }

private fun SemanticsNode.allTexts(): List<String> =
    config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        listOfNotNull(config.getOrNull(SemanticsProperties.EditableText)?.text) + children.flatMap { it.allTexts() }

/** What a screen reader calls the control tagged [tag], when that is more than the words on it. */
private fun ComposeTestRule.spokenName(tag: String): String =
    onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.joinToString()

/** Waits until the date row [field] stands on [day], as in "1월 14일 목요일, 2일 뒤". */
internal fun ComposeTestRule.awaitDay(field: String, day: String) {
    awaitTag(field)
    waitUntil("$field on $day, not '${spokenName(field)}'", WAIT_MILLIS) { spokenName(field).endsWith(", $day") }
}

/** A long page also composes the item it would show next; that one has no place on the page yet and is not shown. */
internal fun ComposeTestRule.isShown(tag: String): Boolean =
    onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().any { it.layoutInfo.isPlaced }

/**
 * Screens read Room on IO after they compose, and Compose's idle sync does not wait for that. So
 * every helper waits for [tag] first.
 */
internal fun ComposeTestRule.awaitTag(tag: String, timeoutMillis: Long = WAIT_MILLIS) {
    waitUntil("a node tagged '$tag'", timeoutMillis) { isShown(tag) || scrollPageTo(tag) }
}

/** A long page draws only what is on screen, so what is further down has to be scrolled to before it is there. */
private fun ComposeTestRule.scrollPageTo(tag: String): Boolean {
    if (!isShown("page-list")) return false
    return try {
        onNodeWithTag("page-list", useUnmergedTree = true).performScrollToNode(hasTestTag(tag))
        true
    } catch (e: AssertionError) {
        false
    }
}

internal fun ComposeTestRule.awaitGone(tag: String, timeoutMillis: Long = WAIT_MILLIS) {
    waitUntil("no node tagged '$tag'", timeoutMillis) { !isShown(tag) }
}

/** Waits until a text under [tag] contains [value]; says what was there instead when it never does. */
internal fun ComposeTestRule.awaitText(tag: String, value: String, timeoutMillis: Long = WAIT_MILLIS) {
    var seen = emptyList<String>()
    try {
        waitUntil(timeoutMillis) {
            seen = textsOf(tag)
            seen.any { value in it }
        }
    } catch (e: Throwable) {
        throw AssertionError("'$tag' never showed '$value'; last seen: $seen", e)
    }
}

/** The node tagged [tag], scrolled into view when it is on a page that scrolls; a part of a card when it is no node of its own. */
internal fun ComposeTestRule.node(tag: String): SemanticsNodeInteraction {
    awaitTag(tag)
    val node = onNodeWithTag(tag, useUnmergedTree = onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
    val scrolls = generateSequence(node.fetchSemanticsNode().parent) { it.parent }.any { SemanticsActions.ScrollBy in it.config }
    return if (scrolls) node.performScrollTo() else node
}

/**
 * Taps the button tagged [tag] once it takes taps: a list locks its buttons for a moment after a
 * change, and the app's message covers what is behind it until it leaves.
 */
internal fun ComposeTestRule.tap(tag: String) {
    awaitTag(tag)
    waitUntil("'$tag' taking a tap", WAIT_MILLIS) { SemanticsProperties.Disabled !in onNodeWithTag(tag).fetchSemanticsNode().config }
    val node = node(tag)
    waitUntil("'$tag' clear of the message", WAIT_MILLIS) {
        val messages = onAllNodesWithTag("snackbar").fetchSemanticsNodes()
        val covered = messages.any { it.boundsInRoot.overlaps(node.fetchSemanticsNode().boundsInRoot) }
        if (covered) mainClock.advanceTimeBy(500)
        !covered
    }
    node.performClick()
}

internal fun ComposeTestRule.type(tag: String, text: String) {
    node(tag).performTextClearance()
    onNodeWithTag(tag).performTextInput(text)
}

/** The system's back, for the window in front: a dialog, a sheet or the app. An open keyboard takes it first. */
internal fun ComposeTestRule.systemBack() {
    waitForIdle()
    InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
}

/** Leaves the open sheet, which must hold nothing unsaved: it would ask first. */
internal fun ComposeTestRule.closeSheet() {
    tap("sheet-close")
    awaitGone("sheet-close")
}

/** Opens [tab] by its button in the tab bar, leaving the sheet and the screens above the open tab's root first. */
internal fun ComposeTestRule.openTab(tab: Tab) {
    val button = "tab-${tab.name.lowercase()}"
    waitForIdle()
    while (!isShown(button)) if (isShown("sheet-close")) closeSheet() else tap("back")
    tap(button)
}

internal fun ComposeTestRule.openPlant(plantId: Long) {
    openTab(Tab.PLANTS)
    tap("plant-item-$plantId")
    awaitTag("detail-name")
}

/** Opens 전체 기록 from the open plant's detail. */
internal fun ComposeTestRule.openHistory() {
    tap("open-history")
    waitUntil("the history", WAIT_MILLIS) { isShown("history-title") || isShown("history-empty") }
}

/** Taps [action] in the menu of the open plant's detail: `edit-plant`, `menu-history` or `delete-plant`. */
internal fun ComposeTestRule.tapInPlantMenu(action: String) {
    tap("plant-menu")
    tap(action)
}

/** Opens the form that adds a plant from 내 식물 and types [name] in its first step. */
internal fun ComposeTestRule.startPlant(name: String) {
    openTab(Tab.PLANTS)
    tap("add-plant")
    type("plant-name", name)
}

/** Goes on from the step before [step] of the form that adds a plant. */
internal fun ComposeTestRule.goToStep(step: Int) {
    tap("next")
    awaitTag("step-$step")
}

/** Adds a plant without a photo or a schedule from 내 식물, leaves its detail and waits until the list is back. */
internal fun ComposeTestRule.addPlant(name: String, location: String = "") {
    startPlant(name)
    goToStep(2)
    if (location.isNotEmpty()) type("plant-location", location)
    goToStep(3)
    goToStep(4)
    tap("save-without-schedule")
    awaitTag("detail-name")
    tap("back")
    awaitTag("tab-plants")
}

/** Picks an interval of [days] on an open schedule form: a chip when there is one, else the stepper. */
internal fun ComposeTestRule.pickInterval(days: Int) {
    awaitTag("interval-other")
    if (isShown("interval-$days")) return tap("interval-$days")
    tap("interval-other")
    fun shown() = textsOf("interval-days").single().removeSuffix("일").toIntOrNull() ?: 0
    awaitTag("interval-days")
    while (shown() != days) tap(if (shown() < days) "interval-more" else "interval-less")
    tap("interval-apply")
    awaitGone("interval-sheet")
}

/** Opens the calendar behind [field], turns to the month of [epochDay], picks the day and applies it. */
internal fun ComposeTestRule.pickDay(field: String, epochDay: Long) {
    tap(field)
    awaitTag("calendar-month")
    val wanted = LocalDate.fromEpochDays(epochDay).let { it.year * 12 + it.month.number - 1 }
    fun shown(): Int {
        val (year, month) = Regex("(\\d+)년 (\\d+)월").find(spokenName("calendar-month"))!!.destructured
        return year.toInt() * 12 + month.toInt() - 1
    }
    while (shown() != wanted) {
        tap(if (shown() < wanted) "calendar-next" else "calendar-previous")
        waitForIdle()
    }
    tap("day-$epochDay")
    tap("calendar-apply")
    awaitGone("calendar")
}

/** Saves the open schedule form as it is. The plant's detail is behind it all along, so only the sheet's end says it is over. */
internal fun ComposeTestRule.submitSchedule() {
    tap("save")
    awaitGone("schedule")
    awaitTag("detail-name")
}

/** Fills the open schedule form with both values and saves it. */
internal fun ComposeTestRule.saveSchedule(intervalDays: Int, nextDueEpochDay: Long) {
    pickInterval(intervalDays)
    pickDay("schedule-next-day", nextDueEpochDay)
    submitSchedule()
}

/** Gives plant [plantId] a watering schedule from its detail and leaves the detail open. */
internal fun ComposeTestRule.setWatering(plantId: Long, intervalDays: Int, nextDueEpochDay: Long) {
    openPlant(plantId)
    tap("edit-schedule")
    saveSchedule(intervalDays, nextDueEpochDay)
}

/** Picks [choice] ("snooze" or "skip") for plant [plantId]'s due watering on 오늘. */
internal fun ComposeTestRule.insteadOfWatering(plantId: Long, choice: String) {
    tap("more-$plantId")
    tap("$choice-$plantId")
    awaitGone("watering-more")
}

/** From the open plant's detail: opens its cycle suggestions, says the soil is [soil] and asks for them. */
internal fun ComposeTestRule.askSuggestions(soil: String) {
    tap("open-suggestions")
    answerSoil(soil)
}

internal fun ComposeTestRule.answerSoil(soil: String) {
    tap("soil-$soil")
    tap("suggestion-show")
}

/** The open comparison shows exactly [mine] under 이 기기 and [theirs] under 다른 기기, label and value in turn: of two edits only what differs. */
internal fun ComposeTestRule.awaitConflict(mine: List<String>, theirs: List<String>) {
    awaitText("conflict-mine", mine.last())
    awaitText("conflict-theirs", theirs.last())
    waitForIdle()
    assertEquals(listOf("이 기기") + mine, textsOf("conflict-mine"))
    assertEquals(listOf("다른 기기") + theirs, textsOf("conflict-theirs"))
}

/** Settles the open comparison with [way]: `keep-mine`, `take-theirs` or `deletion-keep`. Nothing is picked before that. */
internal fun ComposeTestRule.settleConflict(way: String) {
    awaitTag(way)
    onNodeWithTag("conflict-apply").assertIsNotEnabled()
    tap(way)
    tap("conflict-apply")
}

/** Settles the open comparison by deleting, which asks once more. */
internal fun ComposeTestRule.settleByDeleting() {
    settleConflict("deletion-delete")
    awaitTag("deletion-question")
    tap("confirm-deletion")
}

/** How long the account row must stay before the switch to other records counts as over. */
private const val SETTLED_MILLIS = 500L

internal fun ComposeTestRule.openAccount(timeoutMillis: Long = WAIT_MILLIS) {
    openTab(Tab.SETTINGS)
    awaitTag("open-account", timeoutMillis)
    tap("open-account")
}

internal fun ComposeTestRule.openBackup(timeoutMillis: Long = WAIT_MILLIS) {
    openTab(Tab.SETTINGS)
    awaitTag("open-backup", timeoutMillis)
    tap("open-backup")
}

/** On the open backup page: says yes to the question before a restore, which opens the file picker. */
internal fun ComposeTestRule.askRestore() {
    tap("restore")
    tap("restore-pick")
}

/** Waits for how the backup or restore of the open page ended. */
internal fun ComposeTestRule.awaitBackupResult(title: String, text: String, timeoutMillis: Long = WAIT_MILLIS) {
    awaitText("backup-result", title, timeoutMillis)
    awaitText("account-message", text, timeoutMillis)
}

/** On the open account screen: says yes to the question before a withdrawal, which asks who it is. */
internal fun ComposeTestRule.openWithdrawal() {
    tap("withdraw-open")
    tap("withdraw-continue")
    awaitTag("withdraw-password")
}

internal fun ComposeTestRule.typeAccount(email: String, password: String) {
    type("account-email-input", email)
    type("account-password", password)
}

/** Signs in with what the open account screen holds and waits until that screen has closed by itself. */
internal fun ComposeTestRule.submitSignIn(timeoutMillis: Long = WAIT_MILLIS) {
    tap("sign-in")
    awaitTag("tab-settings", timeoutMillis)
}

internal fun ComposeTestRule.awaitSignedIn(email: String, timeoutMillis: Long = WAIT_MILLIS) =
    awaitAccountRow("account-summary-email", email, timeoutMillis)

internal fun ComposeTestRule.awaitSignedOut(timeoutMillis: Long = WAIT_MILLIS) =
    awaitAccountRow("account-summary", signInEntry(LeafdamEnvironment.serverConfig.canJoin), timeoutMillis)

/**
 * The screens start over a moment after the account and the stored partition changed. A test that
 * opened another tab before that would lose its screen, so the row has to stay for a while.
 */
private fun ComposeTestRule.awaitAccountRow(tag: String, state: String, timeoutMillis: Long) {
    openTab(Tab.SETTINGS)
    var since: Long? = null
    waitUntil("설정 saying '$state'", timeoutMillis) {
        val now = System.currentTimeMillis()
        val start = if (textsOf(tag) == listOf(state)) since ?: now else null
        since = start
        start != null && now - start >= SETTLED_MILLIS
    }
}

/** Signs in from 설정 and waits until the records of [userId] are the ones on screen; 설정 stays open. */
internal fun ComposeTestRule.signInAs(email: String, password: String, userId: String) {
    openAccount()
    typeAccount(email, password)
    submitSignIn()
    val database = LeafdamEnvironment.database(InstrumentationRegistry.getInstrumentation().targetContext)
    waitUntil("the partition of $userId", WAIT_MILLIS) { runBlocking { AccountPartitions(database).active() } == Partition.Account(userId) }
    awaitSignedIn(email)
}

/** Runs [block] while every write to [tables] fails, as on a phone without free space. */
internal fun whileWritesFail(vararg tables: String, block: () -> Unit) {
    val database = LeafdamEnvironment.database(InstrumentationRegistry.getInstrumentation().targetContext)
    fun run(sql: String) = runBlocking { database.useWriterConnection { connection -> connection.usePrepared(sql) { it.step() } } }
    val writes = tables.flatMap { table -> listOf("INSERT", "UPDATE", "DELETE").map { it to table } }
    writes.forEach { (write, table) -> run("CREATE TRIGGER refuse_${write}_$table BEFORE $write ON $table BEGIN SELECT RAISE(ABORT, 'no space'); END") }
    block()
    writes.forEach { (write, table) -> run("DROP TRIGGER refuse_${write}_$table") }
}
