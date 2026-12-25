package app.leafdam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.CareCloseResult
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.CloseResult
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Artwork
import app.leafdam.design.Badge
import app.leafdam.design.Block
import app.leafdam.design.BottomSheet
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.Hairline
import app.leafdam.design.HeroCard
import app.leafdam.design.Lead
import app.leafdam.design.LocalInButtonGroup
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MenuRow
import app.leafdam.design.MovingColumn
import app.leafdam.design.Notice
import app.leafdam.design.NoticeAction
import app.leafdam.design.NoticeRow
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.Undo
import app.leafdam.design.focusRing
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_bell
import app.leafdam.resources.leafdam_ic_calendar
import app.leafdam.resources.leafdam_ic_check
import app.leafdam.resources.leafdam_ic_cloud
import app.leafdam.resources.leafdam_ic_fertilizer
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_ic_more
import app.leafdam.resources.leafdam_ic_next
import app.leafdam.resources.leafdam_ic_offline
import app.leafdam.resources.leafdam_ic_repot
import app.leafdam.resources.leafdam_ic_water
import app.leafdam.resources.leafdam_plant_monstera
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_empty
import app.leafdam.schedule.CareTask
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.TodayTask
import app.leafdam.schedule.UpcomingCare
import app.leafdam.schedule.nextDueAfter
import app.leafdam.schedule.todayCareTasks
import app.leafdam.schedule.todayTasks
import app.leafdam.schedule.upcomingCare
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.TITLE_REAUTH
import app.leafdam.ui.careCloseMessage
import app.leafdam.ui.careLabel
import app.leafdam.ui.closeMessage
import app.leafdam.ui.conflictNoticeText
import app.leafdam.ui.conflictNoticeTitle
import app.leafdam.ui.dateText
import app.leafdam.ui.dayLabel
import app.leafdam.ui.dueLabel
import app.leafdam.ui.nextWateringText
import app.leafdam.ui.scheduleKindLabel
import app.leafdam.ui.shortName
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource

/** [anyRecord]: some care was already recorded today and not taken back. */
private data class TodayData(
    val plants: List<Plant>,
    val schedules: List<WateringSchedule>,
    val careSchedules: List<CareSchedule>,
    val covers: Map<Long, String>,
    val anyRecord: Boolean,
)

private class Outcome(val message: String, val undo: Undo?)

/** [records] of one plant wait until the user picks what to keep (CF-1, CF-2, CF-3). */
private class ToDecide(val plantId: Long, val plantName: String, val records: Int)

/** Something besides the care that needs the user: in full above the cards, or in one line below them. */
private class Matter(val key: String, val full: @Composable () -> Unit, val line: @Composable () -> Unit)

/**
 * What is due today or overdue, a card for each with its buttons, then the care of the next days.
 * What else needs the user never pushes the cards away: only the most urgent matter stands above
 * them, the others and the reminders take one line each below. Every tap answers with a message; a
 * record it wrote can be taken back from there by the rules of the detail screen, which keep it in
 * the history as canceled. [onChanged] makes the app's screens read again.
 */
@Composable
internal fun TodayScreen(
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
    conflicts: SyncConflicts,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
    sync: SyncStatuses,
    notifications: NotificationUi,
    accounts: Accounts?,
    forgetDeleted: suspend (String) -> Boolean,
    onChanged: () -> Unit,
) {
    var saving by remember { mutableStateOf<String?>(null) }
    var failed by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    val accountState = accounts?.state?.collectAsState()?.value
    suspend fun load() = TodayData(
        plants.getAll(),
        schedules.getAll(),
        care.schedules(),
        growth.covers(),
        anyRecord = watering.recordedOn(today.epochDay) || care.recordedOn(today.epochDay),
    )
    var loaded by remember { mutableStateOf<TodayData?>(null) }
    LaunchedEffect(refreshKey, today.epochDay) { loaded = load() }
    val data = loaded
    val loading = data == null
    // WD-7: recomputed from the loaded rows as soon as today changes, with no reload.
    val tasks = if (data == null) emptyList() else todayTasks(data.plants, data.schedules, today.epochDay)
    val careTasks = if (data == null) emptyList() else todayCareTasks(data.plants, data.careSchedules, today.epochDay)
    val upcoming = if (data == null) emptyList() else upcomingCare(data.plants, data.schedules, data.careSchedules, today.epochDay)
    val toDecide = produceState(emptyList<ToDecide>(), data?.plants, sync) {
        value = deletes.deletedPlants().map { ToDecide(it.plantId, it.plantName, 1) } +
            data?.plants.orEmpty().filter { sync.anyOfPlant(it.id) == SyncState.CONFLICT }
                .map { ToDecide(it.id, it.name, conflicts.forPlant(it.id).size + deletes.forPlant(it.id).size) }
                .filter { it.records > 0 }
    }.value

    /**
     * Runs the change behind [button] of [card]. Until the list stands still again every other tap is
     * dropped. When nothing could be saved the card says so until the next try.
     */
    fun act(card: String, button: String, change: suspend () -> Outcome) {
        if (saving != null) return
        saving = button
        failed = null
        scope.launch {
            val problem = messageOf {
                val outcome = change()
                snackbars.show(outcome.message, outcome.undo)
                null
            }
            if (problem != null) {
                snackbars.show(problem.text)
                failed = card
            }
            onChanged()
            loaded = load()
            delay(SETTLE_MILLIS)
            saving = null
        }
    }

    fun close(task: TodayTask, kind: WateringEventKind) =
        act(wateringCard(task), if (kind == COMPLETED) "done-${task.plant.id}" else "more-${task.plant.id}") {
            val now = clock.nowMillis()
            val id = "w-${task.plant.id}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
            val result = watering.close(task.plant.id, task.schedule.nextDueEpochDay, kind, id, now, clock.zone())
            val undo = (result as? CloseResult.Closed)?.event?.let { Undo(Undo.Kind.WATERING, it.id) }
            Outcome(closeMessage(task.plant.name, result, today), undo)
        }

    fun complete(task: CareTask) = act(careCard(task), "care-done-${careKey(task)}") {
        val now = clock.nowMillis()
        val type = task.schedule.type
        val id = "c-${task.plant.id}-${type.stored}-${task.schedule.nextDueEpochDay}-$now-${Random.nextLong().toULong()}"
        val result = care.complete(task.plant.id, type, task.schedule.nextDueEpochDay, id, now, clock.zone())
        val undo = if (result is CareCloseResult.Closed) Undo(Undo.Kind.CARE, id) else null
        Outcome(careCloseMessage(task.plant.name, type, result, today), undo)
    }

    var moreOf by rememberSaveable { mutableStateOf<Long?>(null) }
    // Kept as it was when the sheet opened: the list may lose the task while the sheet still closes.
    val more = remember(moreOf, loading) { tasks.find { it.plant.id == moreOf } }
    LaunchedEffect(more, loading) { if (more == null && !loading) moreOf = null }

    ScreenScaffold(APP_NAME, loading = loading) {
        if (data == null) return@ScreenScaffold
        val date = dayLabel(today.epochDay, today.epochDay)
        if (data.plants.isEmpty()) {
            AppText(date, Modifier.tagged("today-date"), TextRole.Supporting)
        } else {
            Column(Modifier.fillMaxWidth()) {
                AppText("안녕하세요", role = TextRole.Section)
                AppText(date, Modifier.tagged("today-date"), TextRole.Supporting)
            }
        }

        @Composable
        fun Picture(plant: Plant) = PlantPicture(plant.name, data.covers[plant.id], photos, refreshKey, Modifier.size(72.dp))
        fun open(plant: Plant) = navigator.open(Screen.PlantDetail(plant.id))

        val matters = buildList {
            if (accounts != null && accountState is AccountState.Deleted) {
                val notice = @Composable { AccountNotice(accounts, navigator, forgetDeleted) }
                add(Matter("account", notice, notice))
            }
            if (toDecide.isNotEmpty()) {
                val title = conflictNoticeTitle(toDecide.sumOf { it.records })
                val compare = { navigator.open(Screen.Conflicts(toDecide.first().plantId)) }
                add(
                    Matter(
                        "conflicts",
                        full = {
                            Notice(conflictNoticeText(toDecide.map { it.plantName }), Res.drawable.leafdam_ic_cloud, textTag = "today-conflicts", title = title) {
                                NoticeAction("확인할 기록 보기", "today-open-conflicts", onClick = compare)
                            }
                        },
                        line = { NoticeRow(title, Res.drawable.leafdam_ic_cloud, "today-open-conflicts", "확인할 기록 보기", "today-conflicts", compare) },
                    ),
                )
            }
            val account = { navigator.open(Screen.Account) }
            if (accounts != null && accountState is AccountState.ReauthRequired) {
                add(
                    Matter(
                        "account",
                        full = { AccountNotice(accounts, navigator, forgetDeleted) },
                        line = { NoticeRow(TITLE_REAUTH, Res.drawable.leafdam_ic_info, "open-account", "다시 로그인", "reauth-notice", account) },
                    ),
                )
            }
            if (accountState is AccountState.SignedIn && accountState.offline) {
                val title = "로그인 상태를 확인할 수 없어요"
                add(
                    Matter(
                        "offline",
                        full = {
                            Notice("기록은 계속 이 기기에 저장돼요.", Res.drawable.leafdam_ic_offline, textTag = "today-offline", title = title) {
                                NoticeAction("계정 상태 보기", "today-account", onClick = account)
                            }
                        },
                        line = { NoticeRow(title, Res.drawable.leafdam_ic_offline, "today-account", "계정 상태 보기", "today-offline", account) },
                    ),
                )
            }
        }

        val blocks = buildList {
            val due = (tasks.map { it.plant.id } + careTasks.map { it.plant.id }).distinct().size
            if (due > 0) add(Block("summary") { TodaySummary(due, data.anyRecord) })
            matters.firstOrNull()?.let { add(Block(it.key, it.full)) }
            if (data.plants.isEmpty()) {
                add(Block("welcome") { Welcome(signedOut = accountState == AccountState.SignedOut, navigator) })
            } else if (due == 0) {
                add(Block("nothing-due") { NothingDue(data, upcoming.isNotEmpty(), navigator) })
            }
            tasks.forEachIndexed { index, task ->
                val card = wateringCard(task)
                val plant = task.plant
                add(
                    Block(card) {
                        TaskCard(
                            plant, "물주기", task.schedule.nextDueEpochDay, today, card, failed == card, { Picture(plant) }, { open(plant) },
                            other = {
                                ActionButton(
                                    "미루기 · 건너뛰기",
                                    "more-${plant.id}",
                                    icon = Res.drawable.leafdam_ic_more,
                                    locked = saving != null,
                                    busy = saving == "more-${plant.id}",
                                    description = "${plant.name} 물주기 미루기 또는 건너뛰기",
                                ) { moreOf = plant.id }
                            },
                        ) {
                            DoneButton("물 줬어요", "done-${plant.id}", saving, filled = index == 0, "${plant.name} 물주기 완료") { close(task, COMPLETED) }
                        }
                    },
                )
            }
            // Fertilizing and repotting due today or overdue, under the waterings (docs/care-schedules.md).
            careTasks.forEachIndexed { index, task ->
                val card = careCard(task)
                val plant = task.plant
                val type = task.schedule.type
                val fertilizing = type == CareType.FERTILIZING
                add(
                    Block(card) {
                        TaskCard(plant, careLabel(type), task.schedule.nextDueEpochDay, today, card, failed == card, { Picture(plant) }, { open(plant) }) {
                            DoneButton(
                                if (fertilizing) "비료 줬어요" else "분갈이했어요",
                                "care-done-${careKey(task)}",
                                saving,
                                filled = tasks.isEmpty() && index == 0,
                                if (fertilizing) "${plant.name}에 비료 주기 완료" else "${plant.name} 분갈이 완료",
                            ) { complete(task) }
                        }
                    },
                )
            }
            matters.drop(1).forEach { add(Block(it.key, it.line)) }
            // N-1: the list is there without the reminders, so they never take its place.
            if (notifications.blocked && data.schedules.isNotEmpty()) {
                add(
                    Block("notifications") {
                        NoticeRow(
                            TITLE_NOTIFICATIONS_BLOCKED, Res.drawable.leafdam_ic_bell, "notification-settings", "알림 설정 열기", "notifications-blocked",
                            notifications.onOpenSettings,
                        )
                    },
                )
            }
            if (upcoming.isNotEmpty()) {
                add(Block("upcoming-title") { SectionHead("곧 돌아오는 돌봄") })
                add(Block("upcoming") { UpcomingCard(upcoming, today, ::open) })
            }
        }
        MovingColumn(blocks)
    }

    if (more != null) MoreSheet(more, today, onDismiss = { moreOf = null }) { close(more, it) }
}

private fun wateringCard(task: TodayTask) = "today-item-${task.plant.id}"

private fun careCard(task: CareTask) = "today-care-${careKey(task)}"

private fun careKey(task: CareTask) = "${task.schedule.type.stored}-${task.plant.id}"

@Composable
private fun TodaySummary(plants: Int, anyRecord: Boolean) {
    HeroCard(Modifier.semantics(mergeDescendants = true) {}, "today-summary") {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                AppText(if (anyRecord) "아직 할 일이 있어요" else "지금 할 수 있는 돌봄", role = TextRole.Supporting)
                AppText("오늘 돌볼 식물 ${plants}개", role = TextRole.Headline)
            }
            if (LocalDensity.current.fontScale < Dimens.LARGE_FONT_SCALE) Artwork(Res.drawable.leafdam_plant_monstera, Modifier.size(92.dp))
        }
    }
}

/** The first start, and every time there is no plant: what the app is for and the one thing to do. Nothing remembers that it was seen. */
@Composable
private fun Welcome(signedOut: Boolean, navigator: ScreenNavigator) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.lg)) {
        Artwork(Res.drawable.leafdam_scene_empty, Modifier.fillMaxWidth().height(200.dp))
        Lead("식물과 함께\n하루를 시작해요", "물 줄 날부터 새 잎이 난 날까지 한곳에 남겨요.", titleTag = "today-empty")
        AppCard {
            ActionButton("첫 식물 추가하기", "add-first-plant", Modifier.fillMaxWidth(), ButtonStyle.Filled) { navigator.open(Screen.AddPlant) }
            if (signedOut) ActionButton("이미 계정이 있어요", "welcome-account", Modifier.fillMaxWidth()) { navigator.open(Screen.Account) }
        }
    }
}

/** In place of the cards: nothing is left for today, or no plant has a schedule. */
@Composable
private fun NothingDue(data: TodayData, anyUpcoming: Boolean, navigator: ScreenNavigator) {
    // The list below looks one week ahead: a free week still has schedules, only later ones.
    val anySchedule = data.schedules.isNotEmpty() || data.careSchedules.isNotEmpty()
    val next = if (anyUpcoming) {
        "식물도 오늘은 한숨 돌려요. 다음 일정은 아래에서 확인해요."
    } else {
        "앞으로 일주일은 돌볼 일이 없어요. 다음 일정은 내 식물에서 확인해요."
    }
    // Postponed and skipped care is not done, so the title only says that nothing is left.
    val (title, text) = if (anySchedule) {
        "오늘 남은 돌봄이 없어요" to next
    } else {
        "아직 돌봄 일정이 없어요" to "식물에 물 줄 날을 정하면 오늘 할 일을 여기서 알려 드려요."
    }
    val drawing = if (anySchedule) Res.drawable.leafdam_scene_all_done else Res.drawable.leafdam_scene_empty
    EmptyState(title, text, "today-empty", drawing, supportingTag = "today-empty-text") {
        ActionButton("내 식물 보기", "show-plants", it, ButtonStyle.Filled, onClick = navigator::showPlants)
    }
}

/** [done] is what the card is for; with large letters it stands above [other], so it is in sight first. */
@Composable
private fun TaskCard(
    plant: Plant,
    label: String,
    due: Long,
    today: Today,
    tag: String,
    failed: Boolean,
    picture: @Composable () -> Unit,
    onOpen: () -> Unit,
    other: @Composable () -> Unit = {},
    done: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = MaterialTheme.shapes.medium
    AppCard {
        Row(
            Modifier.fillMaxWidth().clip(shape).focusRing(interaction, shape)
                .clickable(interaction, ripple(), onClickLabel = "식물 상세 보기", role = Role.Button, onClick = onOpen)
                .tagged(tag),
            Arrangement.spacedBy(Spacing.md),
            Alignment.CenterVertically,
        ) {
            picture()
            Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.xs)) {
                AppText(plant.name, role = TextRole.Title, maxLines = 2)
                if (due == today.epochDay) {
                    AppText("오늘 $label", role = TextRole.Supporting)
                } else {
                    AppText("$label ${dateText(due, today.epochDay)} 예정", role = TextRole.Supporting)
                    Badge(dueLabel(due, today.epochDay), problem = true)
                }
            }
            AppIcon(Res.drawable.leafdam_ic_next)
        }
        if (failed) AppText(MESSAGE_SAVE_FAILED, Modifier.tagged("$tag-failed"), TextRole.Error)
        val doneFirst = LocalDensity.current.fontScale >= Dimens.LARGE_FONT_SCALE
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            if (doneFirst) done()
            // Only words, so less room at their sides does: at 360dp the two then fit beside each other.
            CompositionLocalProvider(LocalInButtonGroup provides true, content = other)
            if (!doneFirst) done()
        }
    }
}

@Composable
private fun DoneButton(text: String, tag: String, saving: String?, filled: Boolean, description: String, onClick: () -> Unit) = ActionButton(
    text,
    tag,
    style = if (filled) ButtonStyle.Filled else ButtonStyle.Outlined,
    icon = Res.drawable.leafdam_ic_check,
    locked = saving != null,
    busy = saving == tag,
    description = description,
    onClick = onClick,
)

@Composable
private fun UpcomingCard(upcoming: List<UpcomingCare>, today: Today, onOpen: (Plant) -> Unit) = AppCard {
    val rows = upcoming.mapIndexed { index, care ->
        val key = "${care.kind.name.lowercase()}-${care.plant.id}"
        Block(key) {
            Column {
                if (index > 0) Hairline()
                MenuRow(
                    kindIcon(care.kind),
                    "${shortName(care.plant.name)} ${scheduleKindLabel(care.kind)}",
                    "upcoming-$key",
                    "${dayLabel(care.dueEpochDay, today.epochDay)} · ${dueLabel(care.dueEpochDay, today.epochDay)}",
                ) { onOpen(care.plant) }
            }
        }
    }
    MovingColumn(rows, gap = 0.dp)
}

internal fun kindIcon(kind: ScheduleKind): DrawableResource = when (kind) {
    ScheduleKind.WATERING -> Res.drawable.leafdam_ic_water
    ScheduleKind.FERTILIZING -> Res.drawable.leafdam_ic_fertilizer
    ScheduleKind.REPOTTING -> Res.drawable.leafdam_ic_repot
}

/** What else can be done about a due watering, each with the day it leads to. */
@Composable
private fun MoreSheet(task: TodayTask, today: Today, onDismiss: () -> Unit, onPick: (WateringEventKind) -> Unit) {
    val plant = task.plant
    fun next(kind: WateringEventKind) = nextWateringText(task.schedule.nextDueAfter(kind, today.epochDay), today)
    BottomSheet("이번 물주기", "watering-more", onDismiss, "${plant.name} · ${dayLabel(task.schedule.nextDueEpochDay, today.epochDay)}") { close ->
        AppCard {
            // Both act at once, so neither has the arrow of a row that leads on.
            MenuRow(Res.drawable.leafdam_ic_calendar, "내일로 미루기", "snooze-${plant.id}", next(SNOOZED), trailing = {}) { close { onPick(SNOOZED) } }
            Hairline()
            MenuRow(Res.drawable.leafdam_ic_next, "이번 회차 건너뛰기", "skip-${plant.id}", "원래 간격을 이어 가요. ${next(SKIPPED)}", trailing = {}) {
                close { onPick(SKIPPED) }
            }
        }
        ActionButton("일정 그대로 두기", "watering-more-keep", Modifier.fillMaxWidth()) { close {} }
    }
}
