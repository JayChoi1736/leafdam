package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.approveSuggestion
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Block
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.HeroCard
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MovingColumn
import app.leafdam.design.Notice
import app.leafdam.design.NoticeAction
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.spokenAs
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.cycleSuggestions
import app.leafdam.schedule.seasonOf
import app.leafdam.ui.Change
import app.leafdam.ui.SUGGESTION_INTRO
import app.leafdam.ui.SUGGESTION_STALE
import app.leafdam.ui.every
import app.leafdam.ui.intervalChange
import app.leafdam.ui.nextDueChange
import app.leafdam.ui.scheduleKindLabel
import app.leafdam.ui.scheduleNow
import app.leafdam.ui.soilLabel
import app.leafdam.ui.suggestionAppliedMessage
import app.leafdam.ui.suggestionCondition
import app.leafdam.ui.suggestionKeptMessage
import app.leafdam.ui.suggestionReason
import app.leafdam.ui.suggestionStaleTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the suggestions are computed from: the plant, its schedules and its completion history. */
private class SuggestionData(
    val plant: Plant?,
    val cover: String?,
    val watering: WateringSchedule?,
    val wateringHistory: List<WateringEvent>,
    val careSchedules: List<CareSchedule>,
    val careHistory: List<CareCompletion>,
)

private enum class SuggestionPage { LOADING, PLANT_GONE, NO_SCHEDULE, SOIL, PROPOSALS, NOTHING_TO_CHANGE, ALL_ANSWERED }

/**
 * Cycle suggestions of one plant (docs/care-suggestions.md): the user says how the soil is, and the
 * fixed rules answer with at most one suggestion per schedule, each with its reason and the two
 * answers. Nothing is stored until one is applied, and that only while its schedule is still the
 * one it was computed from. The soil and the answered kinds are kept across a recreation of the
 * activity and forgotten when the screen is left.
 */
@Composable
internal fun SuggestionScreen(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
) {
    var reload by remember { mutableIntStateOf(0) }
    // Saved by name: the soil state, and the schedule kinds; the answered ones joined by ",".
    var soilName by rememberSaveable { mutableStateOf<String?>(null) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var answeredKinds by rememberSaveable { mutableStateOf("") }
    var staleKind by rememberSaveable { mutableStateOf<String?>(null) }
    var failedKind by rememberSaveable { mutableStateOf<String?>(null) }
    var failure by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf<ScheduleKind?>(null) }
    var locked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    val data = produceState<SuggestionData?>(null, plantId, refreshKey, reload) {
        value = SuggestionData(
            plants.get(plantId),
            growth.covers()[plantId],
            schedules.scheduleFor(plantId),
            watering.historyFor(plantId),
            CareType.entries.mapNotNull { type -> care.scheduleFor(plantId, type) },
            care.historyFor(plantId),
        )
    }.value

    fun answer(kind: ScheduleKind) {
        answeredKinds = (answeredKinds.split(',').filter { it.isNotEmpty() } + kind.name).joinToString(",")
    }

    suspend fun settle() {
        delay(SETTLE_MILLIS)
        locked = false
    }

    fun approve(suggestion: CycleSuggestion) {
        if (locked) return // a second tap before the first write finishes
        locked = true
        saving = suggestion.kind
        failedKind = null
        staleKind = null
        scope.launch {
            failure = messageOf {
                if (approveSuggestion(plantId, suggestion, schedules, care)) {
                    snackbars.show(suggestionAppliedMessage(suggestion, today.epochDay))
                } else {
                    staleKind = suggestion.kind.name
                }
                answer(suggestion.kind)
                null
            }
            if (failure != null) failedKind = suggestion.kind.name
            saving = null
            reload++
            settle()
        }
    }

    /** Takes the suggestion off the list; no repository is called, so nothing is saved or queued. */
    fun keep(suggestion: CycleSuggestion) {
        if (locked) return
        locked = true
        failedKind = null
        staleKind = null
        snackbars.show(suggestionKeptMessage(suggestion.kind))
        answer(suggestion.kind)
        scope.launch { settle() }
    }

    val soil = SoilState.entries.firstOrNull { it.name == soilName }
    val answered = answeredKinds.split(',').filter { it.isNotEmpty() }
    val open = if (data == null || soil == null) {
        emptyList()
    } else {
        cycleSuggestions(today.epochDay, soil, data.watering, data.wateringHistory, data.careSchedules, data.careHistory)
            .filter { it.kind.name !in answered }
    }
    val page = when {
        data == null -> SuggestionPage.LOADING
        data.plant == null -> SuggestionPage.PLANT_GONE
        data.watering == null && data.careSchedules.isEmpty() -> SuggestionPage.NO_SCHEDULE
        soil == null || !asked -> SuggestionPage.SOIL
        open.isNotEmpty() -> SuggestionPage.PROPOSALS
        answered.isEmpty() -> SuggestionPage.NOTHING_TO_CHANGE
        else -> SuggestionPage.ALL_ANSWERED
    }
    val leave = leaveGuard(changed = false, saving != null, navigator::back)

    fun editSchedule(kind: ScheduleKind) =
        navigator.open(kind.careType?.let { Screen.EditCareSchedule(plantId, it) } ?: Screen.EditSchedule(plantId))

    @Composable
    fun Picture(modifier: Modifier) = PlantPicture(data?.plant?.name.orEmpty(), data?.cover, photos, refreshKey, modifier, CircleShape)

    @Composable
    fun Stale() {
        val kind = ScheduleKind.entries.firstOrNull { it.name == staleKind } ?: return
        Notice(SUGGESTION_STALE, Res.drawable.leafdam_ic_info, textTag = "suggestion-stale", title = suggestionStaleTitle(kind), problem = true, news = true) {
            NoticeAction("일정 보기", "suggestion-open-schedule") {
                staleKind = null
                editSchedule(kind)
            }
        }
    }

    PageSwitch(page, kind = { it.name }) { shown ->
        ScreenScaffold("관리 주기 제안", onBack = leave, loading = shown == SuggestionPage.LOADING) {
            when (shown) {
                SuggestionPage.LOADING -> Unit
                SuggestionPage.PLANT_GONE -> Gone(PLANT_GONE, navigator)
                SuggestionPage.NO_SCHEDULE ->
                    EmptyState("먼저 관리 일정을 정해 주세요", "일정이 있어야 이 식물에 맞는 주기를 살펴볼 수 있어요.", "suggestions-no-schedule") {
                        ActionButton("물주기 일정 정하기", "suggestion-add-schedule", it, ButtonStyle.Filled) { editSchedule(ScheduleKind.WATERING) }
                    }
                SuggestionPage.SOIL -> {
                    Lead("흙은 지금 어때요?", SUGGESTION_INTRO, titleTag = "suggestion-ask", supportingTag = "suggestion-intro")
                    AppCard {
                        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterHorizontally) {
                            Picture(Modifier.size(160.dp))
                            data?.plant?.let { AppText(it.name, Modifier.tagged("suggestion-plant"), TextRole.Title) }
                        }
                        ChoiceChips(SoilState.entries.map { Choice(it, soilLabel(it), "soil-${it.name.lowercase()}") }, soil) { soilName = it.name }
                        ActionButton("제안 보기", "suggestion-show", Modifier.fillMaxWidth(), ButtonStyle.Filled, enabled = soil != null) { asked = true }
                    }
                }
                SuggestionPage.PROPOSALS -> {
                    Lead("이렇게 돌봐 볼까요?", "지금 일정은 적용하기 전까지 그대로예요.")
                    val blocks = buildList {
                        if (staleKind != null) add(Block("stale") { Stale() })
                        if (soil != null) {
                            add(Block("soil") { SoilLine(suggestionCondition(soil, seasonOf(today.epochDay)), enabled = !locked) { asked = false } })
                        }
                        open.forEachIndexed { index, suggestion ->
                            add(
                                Block(suggestion.kind.name) {
                                    Proposal(
                                        suggestion, today, main = index == 0, saving == suggestion.kind, locked, failure.takeIf { failedKind == suggestion.kind.name },
                                        { Picture(Modifier.size(92.dp)) }, { approve(suggestion) }, { keep(suggestion) },
                                    )
                                },
                            )
                        }
                    }
                    MovingColumn(blocks)
                }
                SuggestionPage.NOTHING_TO_CHANGE ->
                    EmptyState(
                        "지금 주기로 돌봐도 좋아요", "기록이 더 쌓이면 다시 살펴볼 수 있어요.", "suggestions-none",
                        Res.drawable.leafdam_scene_all_done,
                    ) {
                        ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back)
                        ActionButton("흙 상태 바꾸기", "change-soil", it) { asked = false }
                    }
                SuggestionPage.ALL_ANSWERED -> {
                    Stale()
                    EmptyState(
                        "제안을 모두 확인했어요", supporting = null, "suggestions-answered", Res.drawable.leafdam_scene_all_done,
                        details = {
                            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md)) {
                                data?.watering?.let { ScheduleRow(ScheduleKind.WATERING, it.intervalDays, it.nextDueEpochDay, today) }
                                data?.careSchedules.orEmpty().forEach { care ->
                                    ScheduleRow(ScheduleKind.entries.first { it.careType == care.type }, care.intervalDays, care.nextDueEpochDay, today)
                                }
                            }
                        },
                    ) { ActionButton("돌아가기", "dismiss", it, ButtonStyle.Filled, onClick = navigator::back) }
                }
            }
        }
    }
}

/** One schedule as it is now, for a list that is read from the top down. */
@Composable
private fun ScheduleRow(kind: ScheduleKind, intervalDays: Int, nextDueEpochDay: Long, today: Today) =
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
        AppIcon(kindIcon(kind), tint = MaterialTheme.colorScheme.primary)
        FlowRow(Modifier.weight(1f), Arrangement.spacedBy(Spacing.sm), itemVerticalAlignment = Alignment.CenterVertically) {
            AppText(scheduleKindLabel(kind), role = TextRole.Strong)
            AppText(
                scheduleNow(kind, intervalDays, nextDueEpochDay, today.epochDay), Modifier.tagged("suggestions-schedule-${kind.name.lowercase()}"),
                TextRole.Supporting,
            )
        }
    }

/** What the suggestions below were made for, and the way to another answer. */
@Composable
private fun SoilLine(condition: String, enabled: Boolean, onChange: () -> Unit) {
    AppCard(padding = PaddingValues(start = Spacing.lg, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
            AppText(condition, Modifier.weight(1f).tagged("suggestion-condition"), TextRole.Supporting)
            ActionButton("바꾸기", "change-soil", enabled = enabled, description = "흙 상태 바꾸기", onClick = onChange)
        }
    }
}

/** One suggestion: the new interval large, then what changes, why, and the two answers. [main]: the first one has the page's filled button. */
@Composable
private fun Proposal(
    suggestion: CycleSuggestion,
    today: Today,
    main: Boolean,
    saving: Boolean,
    locked: Boolean,
    failure: Answer?,
    picture: @Composable () -> Unit,
    onApply: () -> Unit,
    onKeep: () -> Unit,
) {
    val key = suggestion.kind.name.lowercase()
    val label = scheduleKindLabel(suggestion.kind)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        HeroCard(Modifier.semantics(mergeDescendants = true) {}, "suggestion-$key") {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    AppText("$label 추천 주기", role = TextRole.Supporting)
                    AppText(every(suggestion.kind, suggestion.intervalDays), role = TextRole.Number)
                }
                if (LocalDensity.current.fontScale < Dimens.LARGE_FONT_SCALE) picture()
            }
        }
        AppCard {
            ChangeText(intervalChange(suggestion), "suggestion-change-$key", TextRole.Title)
            AppText(suggestionReason(suggestion), Modifier.tagged("suggestion-reason-$key"))
            Column {
                AppText("다음 $label", role = TextRole.Supporting)
                ChangeText(nextDueChange(suggestion, today.epochDay), "suggestion-next-$key", TextRole.Strong)
            }
            failure?.let { AnswerLine(it, "suggestion-message") }
            ActionButton(
                if (saving) "적용 중" else "이 제안 적용",
                "suggestion-approve-$key",
                Modifier.fillMaxWidth(),
                if (main) ButtonStyle.Filled else ButtonStyle.Outlined,
                busy = saving,
                locked = locked,
                description = "$label 제안 적용",
                onClick = onApply,
            )
            ActionButton(
                "현재 일정 유지",
                "suggestion-reject-$key",
                Modifier.fillMaxWidth(),
                locked = locked,
                description = "현재 $label 일정 유지",
                onClick = onKeep,
            )
        }
    }
}

@Composable
private fun ChangeText(change: Change, tag: String, role: TextRole) = AppText(change.drawn, Modifier.tagged(tag).spokenAs(change.spoken), role)
