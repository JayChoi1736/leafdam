package app.leafdam

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Artwork
import app.leafdam.design.BackHandler
import app.leafdam.design.ButtonStyle
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.Motion
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.StepProgress
import app.leafdam.design.TextRole
import app.leafdam.design.WhileOnTop
import app.leafdam.design.leaveGuard
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_scene_empty
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.MESSAGE_PLANT_ADDED
import app.leafdam.ui.MESSAGE_PLANT_ADDED_WITHOUT_PHOTO
import app.leafdam.ui.PlantInput
import app.leafdam.ui.ScheduleInput
import app.leafdam.ui.WATERING_INTERVALS
import app.leafdam.ui.firstPhotoMessage
import app.leafdam.ui.knownPlaces
import app.leafdam.ui.nameProblem
import app.leafdam.ui.parsePlantInput
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

private enum class AddStep { NAME, PLACE, PHOTO, WATERING }

/**
 * Adds a plant in four short steps of one visit; only its name is required. What was entered belongs
 * to the form, not to a step, so it survives going back and forth.
 *
 * [save] stores the plant and its schedule together at the end. The photo follows as the plant's
 * first growth record. When only the photo fails, the plant stays and the form still closes, so that
 * a retry cannot add it twice.
 */
@Composable
internal fun AddPlantForm(
    plants: PlantRepository,
    recentPlaces: RecentPlaces,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    save: suspend (PlantInput.Valid, ScheduleInput?) -> Plant,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
    onScheduleSaved: () -> Unit,
) {
    var step by rememberSaveable { mutableStateOf(AddStep.NAME) }
    var name by rememberSaveable { mutableStateOf("") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedPlace by rememberSaveable { mutableStateOf<String?>(null) }
    var otherPlace by rememberSaveable { mutableStateOf("") }
    val photoDraft = rememberPhotoDraft(saved = null, photos, clock, ::firstPhotoMessage)
    val schedule = rememberSaveable(saver = ScheduleDraft.Saver) { ScheduleDraft(null, null) }
    var saveError by remember { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf(false) }
    var withSchedule by remember { mutableStateOf(false) }
    val places = produceState<List<String>?>(null) { value = knownPlaces(plants.getAll(), recentPlaces.plantIds) }.value
    val nameFocus = remember { FocusRequester() }
    val placeFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    val changed = name.isNotEmpty() || pickedPlace != null || otherPlace.isNotEmpty() || photoDraft.changed || schedule.changed
    val leave = leaveGuard(changed, saving) {
        scope.launch {
            photoDraft.discard()
            navigator.back()
        }
    }

    fun back() {
        if (step == AddStep.NAME) {
            leave()
        } else if (!saving) {
            saveError = null
            step = AddStep.entries[step.ordinal - 1]
        }
    }
    // After the guard: of two enabled handlers the one composed last gets the system's back.
    BackHandler(enabled = step != AddStep.NAME, onBack = ::back)

    fun leaveName() {
        nameError = nameProblem(name)
        if (nameError != null) nameFocus.requestFocus() else step = AddStep.PLACE
    }

    fun submit(scheduled: Boolean) {
        if (saving) return // a second tap before recomposition must not add a second plant
        val watering = if (scheduled) schedule.check(clock.todayEpochDay(), WATERING_INTERVALS.maxDays) ?: return else null
        when (val input = parsePlantInput(name, pickedPlace ?: otherPlace)) {
            PlantInput.BlankName -> {
                nameError = ERROR_BLANK_NAME
                step = AddStep.NAME
            }
            is PlantInput.Valid -> {
                saving = true
                saveError = null
                withSchedule = scheduled
                scope.launch {
                    lateinit var plant: Plant
                    saveError = messageOf {
                        plant = save(input, watering)
                        null
                    }
                    if (saveError != null) {
                        saving = false
                        return@launch
                    }
                    if (input.location != null) recentPlaces.chosenFor(plant.id)
                    val photo = photoDraft.photo
                    val complete = photo == null || addFirstPhoto(photo, plant.id, growth, photos, clock)
                    snackbars.show(if (complete) MESSAGE_PLANT_ADDED else MESSAGE_PLANT_ADDED_WITHOUT_PHOTO)
                    navigator.replace(Screen.PlantDetail(plant.id))
                    if (watering != null) onScheduleSaved() // last: it may open the system's permission dialog
                }
            }
        }
    }

    val distance = with(LocalDensity.current) { Motion.slide.roundToPx() }
    AnimatedContent(
        step,
        Modifier.fillMaxSize(),
        transitionSpec = { slide(if (targetState > initialState) distance else -distance) },
    ) { page ->
        WhileOnTop {
            when (page) {
                AddStep.NAME -> StepPage(
                    page, "어떤 식물인가요?", "나중에 알아보기 쉬운 이름이면 돼요.", ::back,
                    button = { ActionButton("다음", "next", it, ButtonStyle.Filled) { leaveName() } },
                ) {
                    AppCard {
                        LabeledField(
                            "식물 이름", name, "plant-name", nameError, placeholder = "예: 몬스테라", imeAction = ImeAction.Next,
                            onImeAction = { leaveName() }, focus = nameFocus,
                        ) { typed ->
                            name = typed
                            nameError = nameError?.let { nameProblem(typed) }
                        }
                    }
                    FocusOnOpen(nameFocus)
                }
                AddStep.PLACE -> StepPage(
                    page, "어디에서 키우나요?", "지금 정하지 않아도 괜찮아요.", ::back, loading = places == null,
                    button = { ActionButton("다음", "next", it, ButtonStyle.Filled) { step = AddStep.PHOTO } },
                ) {
                    val known = places.orEmpty()
                    AppCard {
                        if (known.isNotEmpty()) {
                            AppText("전에 쓴 장소", role = TextRole.Title)
                            PlaceChips(known, pickedPlace) {
                                pickedPlace = if (it == pickedPlace) null else it
                                otherPlace = ""
                            }
                        }
                        LabeledField(
                            if (known.isEmpty()) "장소" else "다른 장소", otherPlace, "plant-location", null, placeholder = "예: 책상 한쪽",
                            onImeAction = { step = AddStep.PHOTO }, focus = placeFocus,
                        ) {
                            otherPlace = it
                            pickedPlace = null
                        }
                    }
                    if (known.isEmpty()) FocusOnOpen(placeFocus) // else the keyboard would hide the chips
                }
                AddStep.PHOTO -> StepPage(
                    page, "첫 사진을 남길까요?", "사진을 고르면 오늘의 첫 성장 기록으로 저장돼요.", ::back,
                    button = {
                        ActionButton("다음", "next", it, ButtonStyle.Filled, enabled = !photoDraft.copying) { step = AddStep.WATERING }
                    },
                ) {
                    AppCard {
                        PhotoSlot(photoDraft, photos, enabled = true, onRemove = photoDraft::remove) {
                            Artwork(Res.drawable.leafdam_scene_empty, Modifier.fillMaxWidth().height(180.dp))
                        }
                    }
                }
                AddStep.WATERING -> StepPage(
                    page, "물 주는 날을 정해요", "지금 정하기 어렵다면 나중에 추가해도 돼요.", ::back,
                    button = {
                        // Both ways to finish stay in sight, whatever of the schedule is on screen.
                        Column(it, Arrangement.spacedBy(Spacing.sm)) {
                            val adding = saving && !withSchedule
                            val whole = Modifier.fillMaxWidth()
                            ActionButton(if (adding) "저장 중" else "일정 없이 추가", "save-without-schedule", whole, enabled = !saving, busy = adding) {
                                submit(scheduled = false)
                            }
                            val busy = saving && withSchedule
                            ActionButton(if (busy) "저장 중" else "식물과 일정 추가", "save", whole, ButtonStyle.Filled, enabled = !saving, busy = busy) {
                                submit(scheduled = true)
                            }
                        }
                    },
                ) {
                    ScheduleFields(schedule, WATERING_INTERVALS, today, enabled = !saving)
                    saveError?.let { AnswerNotice(it, "save-error") }
                }
            }
        }
    }
}

@Composable
private fun StepPage(
    step: AddStep,
    title: String,
    supporting: String,
    onBack: () -> Unit,
    button: @Composable (Modifier) -> Unit,
    loading: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) = ScreenScaffold("식물 추가", onBack, loading, bottomBar = { MainActionBar(button) }) {
    StepProgress(step.ordinal + 1, AddStep.entries.size)
    Lead(title, supporting)
    content()
}

/** Stores [photo] as the first growth record of plant [plantId], today. When that fails it answers false and leaves no file behind. */
private suspend fun addFirstPhoto(
    photo: GrowthPhoto,
    plantId: Long,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
): Boolean {
    val stored = try {
        photos.keep(photo.id) &&
            growth.save(newId("g", clock), plantId, clock.todayEpochDay(), "", photo, clock.nowMillis()) is GrowthSaveResult.Saved
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
    if (!stored) {
        photos.delete(photo.id)
        photos.discardStaged(photo.id)
    }
    return stored
}
