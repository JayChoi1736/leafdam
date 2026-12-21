package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import kotlin.coroutines.cancellation.CancellationException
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
    navigator: Navigator,
) {
    var reload by remember { mutableIntStateOf(0) }
    // Saved by name: the soil state, and the schedule kinds approved, rejected or found stale, joined by ",".
    var soilName by rememberSaveable { mutableStateOf<String?>(null) }
    var answeredKinds by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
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

    fun approve(suggestion: CycleSuggestion) {
        if (busy) return // a second tap before the first write finishes
        busy = true
        scope.launch {
            try {
                val applied = approveSuggestion(plantId, suggestion, schedules, care)
                message = if (applied) suggestionApprovedMessage(suggestion) else suggestionStaleMessage(suggestion.kind)
                answer(suggestion.kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = MESSAGE_SAVE_FAILED
            }
            busy = false
            reload++
        }
    }

    /** Takes the suggestion off the list; no repository is called, so nothing is saved or queued. */
    fun reject(suggestion: CycleSuggestion) {
        if (busy) return
        message = suggestionRejectedMessage(suggestion.kind)
        answer(suggestion.kind)
    }

    ScreenColumn {
        if (data == null) return@ScreenColumn
        val plant = data.plant
        if (plant == null) {
            Title("식물을 찾을 수 없어요")
            ActionButton("돌아가기", "back") { navigator.back() }
            return@ScreenColumn
        }
        Title("관리 주기 제안")
        BasicText(plant.name, Modifier.testTag("suggestion-plant"), style = BodyStyle.copy(fontWeight = FontWeight.Bold))
        if (data.watering == null && data.careSchedules.isEmpty()) {
            BasicText(SUGGESTIONS_NO_SCHEDULE, Modifier.testTag("suggestions-no-schedule"), style = SecondaryStyle)
            ActionButton("돌아가기", "back") { navigator.back() }
            return@ScreenColumn
        }
        BasicText(SUGGESTION_INTRO, Modifier.testTag("suggestion-intro"), style = SecondaryStyle)
        val soil = SoilState.entries.firstOrNull { it.name == soilName }
        for (option in SoilState.entries) {
            ActionButton(soilLabel(option), "soil-${option.name.lowercase()}", enabled = !busy, primary = option == soil) {
                soilName = option.name
                message = null
            }
        }
        if (soil != null) {
            val season = seasonOf(today.epochDay)
            BasicText(suggestionCondition(soil, season), Modifier.testTag("suggestion-condition"), style = BodyStyle)
            message?.let {
                BasicText(it, Modifier.testTag("suggestion-message"), style = if (it == MESSAGE_SAVE_FAILED) ErrorStyle else BodyStyle)
            }
            val answered = answeredKinds.split(',').toSet()
            val shown = cycleSuggestions(
                today.epochDay, soil, data.watering, data.wateringHistory, data.careSchedules, data.careHistory,
            ).filter { it.kind.name !in answered }
            // After the last suggestion was answered the message alone says what happened.
            if (shown.isEmpty() && message == null) {
                BasicText(SUGGESTIONS_NONE, Modifier.testTag("suggestions-none"), style = SecondaryStyle)
            }
            shown.forEach { suggestion ->
                val key = suggestion.kind.name.lowercase()
                val label = scheduleKindLabel(suggestion.kind)
                Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText(
                        suggestionChange(suggestion),
                        Modifier.testTag("suggestion-change-$key"),
                        style = BodyStyle.copy(fontWeight = FontWeight.Bold),
                    )
                    BasicText(suggestionReason(suggestion), Modifier.testTag("suggestion-reason-$key"), style = BodyStyle)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton(
                            "승인",
                            "suggestion-approve-$key",
                            enabled = !busy,
                            primary = true,
                            modifier = Modifier.weight(1f),
                            description = "$label 제안 승인",
                        ) { approve(suggestion) }
                        ActionButton(
                            "거절",
                            "suggestion-reject-$key",
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            description = "$label 제안 거절",
                        ) { reject(suggestion) }
                    }
                }
            }
        }
        ActionButton("돌아가기", "back") { navigator.back() }
    }
}
