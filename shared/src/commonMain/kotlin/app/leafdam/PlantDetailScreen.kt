package app.leafdam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import app.leafdam.data.CareRepository
import app.leafdam.data.CareType
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.HeroCard
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MenuAction
import app.leafdam.design.Notice
import app.leafdam.design.NoticeAction
import app.leafdam.design.OverflowMenu
import app.leafdam.design.PHOTO_SIDE
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.spokenAs
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_add
import app.leafdam.resources.leafdam_ic_calendar
import app.leafdam.resources.leafdam_ic_delete
import app.leafdam.resources.leafdam_ic_edit
import app.leafdam.resources.leafdam_ic_fertilizer
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_ic_photo
import app.leafdam.resources.leafdam_ic_repot
import app.leafdam.resources.leafdam_ic_water
import app.leafdam.ui.MESSAGE_PLANT_WAITS_FOR_CONFLICT
import app.leafdam.ui.PLANT_DELETE_LOSS
import app.leafdam.ui.PLANT_DELETE_LOSS_HERE
import app.leafdam.ui.PlannedCare
import app.leafdam.ui.RecordKind
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.dateText
import app.leafdam.ui.dayLabel
import app.leafdam.ui.dueLabel
import app.leafdam.ui.intervalName
import app.leafdam.ui.nextCare
import app.leafdam.ui.nextCareHeadline
import app.leafdam.ui.nextDueText
import app.leafdam.ui.photoStuck
import app.leafdam.ui.plantDeleteQuestion
import app.leafdam.ui.quoted
import app.leafdam.ui.recordKind
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource

/** The latest growth records shown here; all of them are on the history page. */
private const val PREVIEWED_RECORDS = 3

private data class DetailData(
    val plant: Plant?,
    /** Watering, fertilizing, repotting, those with a schedule. */
    val planned: List<PlannedCare>,
    /** The kind of each care done more than once on one day (CF-4), once per day. */
    val repeated: List<RecordKind>,
    val growth: List<GrowthRecord>,
)

/** One plant: its picture, the care that comes next, every schedule, and its latest growth records. [onlyHere]: no account has it. */
@Composable
internal fun PlantDetailScreen(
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
    navigator: ScreenNavigator,
    sync: SyncStatuses,
    unsent: UnsentChanges,
    onlyHere: Boolean,
) {
    var reload by remember { mutableIntStateOf(0) }
    val data = produceState<DetailData?>(null, plantId, refreshKey, reload) {
        val waterings = schedules.scheduleFor(plantId)?.let { PlannedCare(RecordKind.WATERING, it.intervalDays, it.nextDueEpochDay) }
        val otherCare = CareType.entries.mapNotNull { type -> care.scheduleFor(plantId, type) }
            .map { PlannedCare(it.type.recordKind, it.intervalDays, it.nextDueEpochDay) }
        value = DetailData(
            plants.get(plantId),
            listOfNotNull(waterings) + otherCare,
            watering.sameDayCompletionsFor(plantId).map { RecordKind.WATERING } + care.sameDayFor(plantId).map { it.type.recordKind },
            growth.recordsFor(plantId),
        )
    }.value
    // CF-1, CF-2, CF-3: records of this plant that wait for the user's pick, read again whenever the queue changes.
    // Only a plant with a conflict line is read at all, so the usual screen costs no extra query.
    val hasConflict = sync.anyOfPlant(plantId) == SyncState.CONFLICT
    val conflictCount = produceState(0, plantId, refreshKey, sync) {
        value = if (hasConflict) conflicts.forPlant(plantId).size + deletes.forPlant(plantId).size else 0
    }.value
    var askingToDelete by rememberSaveable { mutableStateOf(false) }
    var deleteProblem by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    fun deletePlant(plant: Plant) {
        if (deleting) return
        deleting = true
        deleteProblem = null
        scope.launch {
            var gone = false
            val problem = messageOf {
                when (val result = plants.delete(plantId)) {
                    is PlantDeleteResult.Deleted -> {
                        gone = true
                        result.photoIds.forEach { photos.delete(it) }
                        null
                    }
                    PlantDeleteResult.WaitsForConflict -> MESSAGE_PLANT_WAITS_FOR_CONFLICT
                    PlantDeleteResult.NotFound -> null
                }
            }
            deleting = false
            if (gone) {
                snackbars.show("${quoted(plant.name)} 삭제했어요.")
                navigator.showPlants()
            } else {
                deleteProblem = problem?.text
                askingToDelete = problem != null
                reload++
            }
        }
    }

    val menu = listOf(
        MenuAction("식물 정보 수정", "edit-plant", Res.drawable.leafdam_ic_edit) { navigator.open(Screen.EditPlant(plantId)) },
        MenuAction("전체 기록", "menu-history", Res.drawable.leafdam_ic_calendar) { navigator.open(Screen.History(plantId)) },
        MenuAction("식물 삭제", "delete-plant", Res.drawable.leafdam_ic_delete, destructive = true) {
            deleteProblem = null
            askingToDelete = true
        },
    )

    ScreenScaffold(
        "식물 상세",
        onBack = navigator::back,
        loading = data == null,
        actions = { if (data?.plant != null) OverflowMenu("식물 관리 메뉴", "plant-menu", menu) },
    ) {
        if (data == null) return@ScreenScaffold
        val plant = data.plant
        if (plant == null) {
            Gone(PLANT_GONE, navigator)
            return@ScreenScaffold
        }
        PlantCard(plant, data.growth.firstOrNull { it.photo != null }, photos, refreshKey, sync, navigator)
        if (conflictCount > 0) {
            Notice("어느 기기의 기록을 남길지 골라 주세요.", Res.drawable.leafdam_ic_info, title = "이 식물에 확인할 기록이 있어요") {
                NoticeAction(conflictButtonLabel(conflictCount), "open-conflicts") { navigator.open(Screen.Conflicts(plantId)) }
            }
        }
        NextCareCard(nextCare(data.planned), today) { navigator.open(scheduleScreen(plantId, it)) }
        CareCards(data.planned, today) { navigator.open(scheduleScreen(plantId, it)) }
        UnsentSchedules(plantId, sync)
        if (data.repeated.isNotEmpty()) {
            // CF-4: both completions stay; the user may delete one of them on the history page.
            val kinds = data.repeated.distinct()
            Notice(
                "한 건만 지울 수 있고 다음 일정은 그대로예요.",
                Res.drawable.leafdam_ic_info,
                textTag = "repeated",
                title = "같은 날 두 번 기록한 ${kinds.singleOrNull()?.label ?: "돌봄"}${if (kinds.size == 1) "가" else "이"} ${data.repeated.size}건 있어요",
                quiet = true,
            ) { NoticeAction("중복 기록 확인", "open-repeated") { navigator.open(Screen.History(plantId, kinds.singleOrNull())) } }
        }
        ActionButton("관리 주기 제안 받기", "open-suggestions") { navigator.open(Screen.Suggestions(plantId)) }

        SectionHead("성장 기록") { ActionButton("전체 기록", "open-history") { navigator.open(Screen.History(plantId)) } }
        GrowthPreview(GrowthCards(plant, photos, refreshKey, today, sync, unsent, navigator), data.growth)

        if (askingToDelete) {
            // CF-3: the plant goes with everything under it, here and on the account's other devices.
            ConfirmDialog(
                plantDeleteQuestion(plant.name),
                if (onlyHere) PLANT_DELETE_LOSS_HERE else PLANT_DELETE_LOSS,
                DialogAction("식물 삭제하기", "confirm-delete-plant") { deletePlant(plant) },
                DialogAction("식물 남기기", "dismiss-delete-plant") { askingToDelete = false },
                titleTag = "delete-plant-title",
                textTag = "delete-plant-question",
                busy = deleting,
                problem = deleteProblem,
                problemTag = "plant-message",
                other = if (deleteProblem == MESSAGE_PLANT_WAITS_FOR_CONFLICT) {
                    DialogAction("기록 비교하기", "compare-before-delete") {
                        askingToDelete = false
                        navigator.open(Screen.Conflicts(plantId))
                    }
                } else {
                    null
                },
            )
        }
    }
}

internal fun scheduleScreen(plantId: Long, kind: RecordKind): Screen =
    kind.careType?.let { Screen.EditCareSchedule(plantId, it) } ?: Screen.EditSchedule(plantId)

internal fun recordIcon(kind: RecordKind): DrawableResource = when (kind) {
    RecordKind.WATERING -> Res.drawable.leafdam_ic_water
    RecordKind.FERTILIZING -> Res.drawable.leafdam_ic_fertilizer
    RecordKind.REPOTTING -> Res.drawable.leafdam_ic_repot
    RecordKind.GROWTH -> Res.drawable.leafdam_ic_photo
}

@Composable
private fun PlantCard(plant: Plant, newest: GrowthRecord?, photos: GrowthPhotos, refreshKey: Int, sync: SyncStatuses, navigator: ScreenNavigator) {
    AppCard(padding = PaddingValues()) {
        val opens = if (newest == null) {
            Modifier
        } else {
            Modifier.clickable(onClickLabel = "사진 크게 보기", role = Role.Button) { navigator.open(Screen.GrowthPhoto(plant.id, newest.id)) }
                .semantics { contentDescription = "${plant.name} 사진" }
        }
        PlantPicture(
            plant.name, newest?.photo?.id, photos, refreshKey,
            Modifier.fillMaxWidth().aspectRatio(4f / 3f).then(opens).tagged("detail-picture"), RectangleShape, PHOTO_SIDE, ContentScale.Fit,
        )
        Column(Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.lg), Arrangement.spacedBy(Spacing.sm)) {
            Lead(plant.name, plant.location ?: "장소를 정하지 않았어요.", titleTag = "detail-name", supportingTag = "detail-location")
            SyncLine(sync.plant(plant.id), "sync-detail-plant")
        }
    }
}

/** What the screen is about: when which care is next, or the way to the first schedule. */
@Composable
private fun NextCareCard(next: PlannedCare?, today: Today, onSchedule: (RecordKind) -> Unit) {
    HeroCard(tag = "next-care") {
        val kind = next?.kind ?: RecordKind.WATERING
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(recordIcon(kind))
            AppText(if (next == null) "다음 돌봄" else "다음 돌봄 · ${kind.label}", role = TextRole.Supporting)
        }
        if (next == null) {
            AppText("아직 일정이 없어요", role = TextRole.Headline)
            AppText("돌볼 날을 정하면 오늘 탭에 보여 드려요.", role = TextRole.Supporting)
            ActionButton("물주기 일정 만들기", "next-care-schedule", style = ButtonStyle.Filled) { onSchedule(kind) }
        } else {
            AppText(nextCareHeadline(next, today.epochDay), Modifier.tagged("next-care-headline"), TextRole.Headline)
            AppText("${dayLabel(next.nextDueEpochDay, today.epochDay)} · ${next.every}", Modifier.tagged("next-care-day"), TextRole.Supporting)
            ActionButton("${kind.label} 일정 바꾸기", "next-care-schedule", style = ButtonStyle.Outlined) { onSchedule(kind) }
        }
    }
}

private val PlannedCare.every: String get() = "${intervalName(intervalDays, inYears = kind == RecordKind.REPOTTING)}마다"

private const val YEAR_ENDS = "년 "

/** The three schedules side by side, one under the other when the letters are large. */
@Composable
private fun CareCards(planned: List<PlannedCare>, today: Today, onSchedule: (RecordKind) -> Unit) {
    val kinds = RecordKind.entries - RecordKind.GROWTH
    val inOneRow = LocalDensity.current.fontScale < Dimens.LARGE_FONT_SCALE
    if (inOneRow) {
        // A day of another year takes two lines, and then the days beside it get as much room.
        val dateLines = if (planned.any { YEAR_ENDS in dateText(it.nextDueEpochDay, today.epochDay) }) 2 else 1
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), Arrangement.spacedBy(Spacing.sm)) {
            kinds.forEach { kind ->
                CareCard(kind, planned.firstOrNull { it.kind == kind }, today, Modifier.weight(1f).fillMaxHeight(), narrow = true, dateLines) { onSchedule(kind) }
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            kinds.forEach { kind -> CareCard(kind, planned.firstOrNull { it.kind == kind }, today, Modifier, narrow = false, dateLines = 1) { onSchedule(kind) } }
        }
    }
}

/** [narrow]: everything centered in one column, else side by side across the page. */
@Composable
private fun CareCard(kind: RecordKind, care: PlannedCare?, today: Today, modifier: Modifier, narrow: Boolean, dateLines: Int, onSchedule: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val watering = kind == RecordKind.WATERING
    val type = kind.careType?.stored
    val due = care?.nextDueEpochDay
    val align = if (narrow) TextAlign.Center else TextAlign.Start

    @Composable
    fun Due(modifier: Modifier) = Column(
        modifier.tagged(if (!watering) "detail-care-$type" else if (due == null) "detail-no-schedule" else "detail-next-due")
            .spokenAs(if (due == null) "${kind.label} 일정이 없어요." else nextDueText(kind.label, due, today.epochDay)),
        horizontalAlignment = if (narrow) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        AppText(kind.label, role = TextRole.Supporting, align = align)
        AppText(
            if (due == null) "일정 없음" else dueLabel(due, today.epochDay),
            role = TextRole.Strong,
            color = if (due == null) colors.onSurfaceVariant else if (due < today.epochDay) colors.error else LocalContentColor.current,
            align = align,
        )
        if (due != null) {
            val date = dateText(due, today.epochDay)
            AppText(date, role = TextRole.Supporting, align = align, minLines = dateLines, drawn = if (narrow) date.replace(YEAR_ENDS, "년\n") else date)
        }
    }

    @Composable
    fun Interval() {
        if (care == null) return
        AppText(care.every, Modifier.tagged(if (watering) "detail-interval" else "detail-care-interval-$type"), TextRole.Supporting, align = align)
    }

    AppCard(
        modifier,
        if (watering) "edit-schedule" else "edit-care-$type",
        onSchedule,
        "${kind.label} 일정 ${if (care == null) "만들기" else "바꾸기"}",
        PaddingValues(horizontal = if (narrow) Spacing.sm else Spacing.lg, vertical = Spacing.lg),
    ) {
        if (narrow) {
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.xs), Alignment.CenterHorizontally) {
                AppIcon(recordIcon(kind), tint = colors.primary)
                Due(Modifier.fillMaxWidth())
                Interval()
            }
        } else {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.lg), Alignment.CenterVertically) {
                AppIcon(recordIcon(kind), tint = colors.primary)
                Due(Modifier.weight(1f))
                Interval()
            }
        }
    }
}

/** The schedules that have not reached the server, each with where it stands; nothing when all have. */
@Composable
private fun UnsentSchedules(plantId: Long, sync: SyncStatuses) {
    val unsent = listOf(Triple(RecordKind.WATERING, sync.schedule(plantId), "sync-schedule")) +
        CareType.entries.map { Triple(it.recordKind, sync.careSchedule(plantId, it), "sync-care-schedule-${it.stored}") }
    if (unsent.all { (_, state, _) -> state == null }) return
    AppCard {
        for ((kind, state, tag) in unsent) {
            if (state == null) continue
            Column {
                AppText("${kind.label} 일정", role = TextRole.Strong)
                SyncLine(state, tag)
            }
        }
    }
}

@Composable
private fun GrowthPreview(cards: GrowthCards, records: List<GrowthRecord>) {
    val plantId = cards.plant.id
    val write = { cards.navigator.open(Screen.EditGrowth(plantId, null)) }
    if (records.isEmpty()) {
        EmptyState("첫 성장을 남겨 볼까요?", "사진이나 메모로 오늘의 식물을 기록해 보세요.", "growth-empty") {
            ActionButton("성장 기록 쓰기", "add-growth", it, ButtonStyle.Outlined, Res.drawable.leafdam_ic_add, onClick = write)
        }
        return
    }
    val older = records.drop(PREVIEWED_RECORDS)
    if (older.any { record -> record.photo?.let { cards.sync.photo(it.id) }?.let(::photoStuck) == true }) {
        Notice("이 기기에서는 계속 볼 수 있어요.", Res.drawable.leafdam_ic_info, textTag = "older-photo-failed", title = "지난 기록에 보내지 못한 사진이 있어요", problem = true) {
            NoticeAction("성장 기록 보기", "open-failed-photos") { cards.navigator.open(Screen.History(plantId, RecordKind.GROWTH)) }
        }
    }
    records.take(PREVIEWED_RECORDS).forEachIndexed { index, record -> GrowthCard(cards, record, index, large = false) }
    if (older.isNotEmpty()) {
        ActionButton("성장 기록 ${records.size}개 모두 보기", "open-growth-history") { cards.navigator.open(Screen.History(plantId, RecordKind.GROWTH)) }
    }
    ActionButton("성장 기록 쓰기", "add-growth", Modifier.fillMaxWidth(), ButtonStyle.Outlined, Res.drawable.leafdam_ic_add, onClick = write)
}
