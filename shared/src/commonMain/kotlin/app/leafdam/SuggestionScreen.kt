package app.leafdam

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.data.approveSuggestion
import app.leafdam.design.announced
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonGroup
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.Lead
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.schedule.CycleSuggestion
import app.leafdam.schedule.ScheduleKind
import app.leafdam.schedule.SoilState
import app.leafdam.schedule.cycleSuggestions
import app.leafdam.schedule.seasonOf
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.SUGGESTIONS_NONE
import app.leafdam.ui.SUGGESTIONS_NO_SCHEDULE
import app.leafdam.ui.SUGGESTION_INTRO
import app.leafdam.ui.scheduleKindLabel
import app.leafdam.ui.soilLabel
import app.leafdam.ui.suggestionApprovedMessage
import app.leafdam.ui.suggestionChange
import app.leafdam.ui.suggestionCondition
import app.leafdam.ui.suggestionReason
import app.leafdam.ui.suggestionRejectedMessage
import app.leafdam.ui.suggestionStaleMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the suggestions are computed from: the plant, its schedules and its completion history. */
private data class SuggestionData(
    val plant: Plant?,
    val watering: WateringSchedule?,
    val wateringHistory: List<WateringEvent>,
    val careSchedules: List<CareSchedule>,
    val careHistory: List<CareCompletion>,
)

/**
 * Cycle suggestions of one plant (docs/care-suggestions.md): the user picks the soil state, the fixed
 * rules answer with at most one suggestion per schedule, each with its reason, 승인 and 거절. Nothing is
 * stored until 승인, which applies the suggestion on screen only while its schedule is still the one it
 * was computed from. The picked soil and the answered kinds are kept across a recreation of the
 * activity and forgotten when the screen is left.
 */
@Composable
internal fun SuggestionScreen(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
) {
    var reload by remember { mutableIntStateOf(0) }
    // Saved by name: the soil state, and the schedule kinds approved, rejected or found stale, joined by ",".
    var soilName by rememberSaveable { mutableStateOf<String?>(null) }
    var answeredKinds by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val data = produceState<SuggestionData?>(null, plantId, refreshKey, reload) {
        value = SuggestionData(
            plants.get(plantId),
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
        saving = true
        scope.launch {
            message = messageOf {
                val applied = approveSuggestion(plantId, suggestion, schedules, care)
                answer(suggestion.kind)
                if (applied) suggestionApprovedMessage(suggestion, today) else suggestionStaleMessage(suggestion.kind)
            }
            saving = false
            reload++
            settle()
        }
    }

    /** Takes the suggestion off the list; no repository is called, so nothing is saved or queued. */
    fun reject(suggestion: CycleSuggestion) {
        if (locked) return
        message = suggestionRejectedMessage(suggestion.kind)
        answer(suggestion.kind)
        locked = true
        scope.launch { settle() }
    }

    val leave = leaveGuard(changed = false, saving, navigator::back)
    ScreenScaffold("관리 주기 제안", onBack = leave, loading = data == null) {
        if (data == null) return@ScreenScaffold
        val plant = data.plant
        if (plant == null) {
            Gone(PLANT_GONE, navigator)
            return@ScreenScaffold
        }
        Lead(plant.name, plant.location, titleTag = "suggestion-plant")
        if (data.watering == null && data.careSchedules.isEmpty()) {
            AppCard { AppText(SUGGESTIONS_NO_SCHEDULE, Modifier.tagged("suggestions-no-schedule")) }
            ActionButton("돌아가기", "dismiss", Modifier.fillMaxWidth(), ButtonStyle.Filled, onClick = navigator::back)
            return@ScreenScaffold
        }
        val soil = SoilState.entries.firstOrNull { it.name == soilName }
        AppCard {
            AppText("흙은 어떤 상태인가요?", role = TextRole.Title)
            ChoiceChips(SoilState.entries.map { Choice(it, soilLabel(it), "soil-${it.name.lowercase()}") }, soil, enabled = !locked) {
                soilName = it.name
                message = null
            }
            AppText(SUGGESTION_INTRO, Modifier.tagged("suggestion-intro"), TextRole.Supporting)
        }
        if (soil == null) return@ScreenScaffold
        AppText(suggestionCondition(soil, seasonOf(today.epochDay)), Modifier.tagged("suggestion-condition"), TextRole.Supporting)
        message?.let {
            AppCard { AppText(it, Modifier.announced().tagged("suggestion-message"), if (it == MESSAGE_SAVE_FAILED) TextRole.Error else TextRole.Body) }
        }
        val answered = answeredKinds.split(',').toSet()
        val shown = cycleSuggestions(
            today.epochDay, soil, data.watering, data.wateringHistory, data.careSchedules, data.careHistory,
        ).filter { it.kind.name !in answered }
        // After the last suggestion was answered the message alone says what happened.
        if (shown.isEmpty() && message == null) {
            AppCard { AppText(SUGGESTIONS_NONE, Modifier.tagged("suggestions-none")) }
        }
        shown.forEachIndexed { index, suggestion ->
            val key = suggestion.kind.name.lowercase()
            val label = scheduleKindLabel(suggestion.kind)
            AppCard {
                AppText(suggestionChange(suggestion, today), Modifier.tagged("suggestion-change-$key"), TextRole.Title)
                AppText(suggestionReason(suggestion), Modifier.tagged("suggestion-reason-$key"), TextRole.Supporting)
                ButtonGroup {
                    ActionButton(
                        "승인",
                        "suggestion-approve-$key",
                        style = if (index == 0) ButtonStyle.Filled else ButtonStyle.Outlined,
                        locked = locked,
                        description = "$label 제안 승인",
                    ) { approve(suggestion) }
                    ActionButton("거절", "suggestion-reject-$key", style = ButtonStyle.Outlined, locked = locked, description = "$label 제안 거절") {
                        reject(suggestion)
                    }
                }
            }
        }
    }
}
