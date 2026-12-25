package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Choice
import app.leafdam.design.ChoiceChips
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.leaveGuard
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.PlantInput
import app.leafdam.ui.knownPlaces
import app.leafdam.ui.nameProblem
import app.leafdam.ui.parsePlantInput
import kotlinx.coroutines.launch

private class PlantFormData(val plant: Plant?, val places: List<String>)

@Composable
internal fun EditPlantForm(plantId: Long, plants: PlantRepository, recentPlaces: RecentPlaces, navigator: ScreenNavigator) {
    val title = "식물 정보"
    val data = produceState<PlantFormData?>(null, plantId) {
        value = PlantFormData(plants.get(plantId), knownPlaces(plants.getAll(), recentPlaces.plantIds))
    }.value
    val plant = data?.plant
    if (plant == null) {
        ScreenScaffold(title, onBack = navigator::back, loading = data == null) { Gone(PLANT_GONE, navigator) }
    } else {
        LoadedPlantForm(title, plant, data.places, plants, recentPlaces, navigator)
    }
}

@Composable
private fun LoadedPlantForm(
    title: String,
    plant: Plant,
    places: List<String>,
    plants: PlantRepository,
    recentPlaces: RecentPlaces,
    navigator: ScreenNavigator,
) {
    var name by rememberSaveable { mutableStateOf(plant.name) }
    var location by rememberSaveable { mutableStateOf(plant.location ?: "") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<Answer?>(null) }
    var saving by remember { mutableStateOf(false) }
    val nameFocus = remember { FocusRequester() }
    val locationFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    val changed = name != plant.name || location != (plant.location ?: "")
    val leave = leaveGuard(changed, saving, navigator::back)

    fun save() {
        if (saving) return // a second tap before recomposition must not save twice
        when (val input = parsePlantInput(name, location)) {
            PlantInput.BlankName -> {
                nameError = ERROR_BLANK_NAME
                nameFocus.requestFocus()
            }
            is PlantInput.Valid -> {
                saving = true
                saveError = null
                scope.launch {
                    saveError = messageOf {
                        plants.update(plant.copy(name = input.name, location = input.location))
                        null
                    }
                    if (saveError == null) {
                        if (input.location != null && input.location != plant.location) recentPlaces.chosenFor(plant.id)
                        snackbars.show("이름과 장소를 저장했어요.")
                        navigator.back()
                    } else {
                        saving = false
                    }
                }
            }
        }
    }

    ScreenScaffold(
        title,
        onBack = leave,
        bottomBar = {
            MainActionBar { ActionButton(if (saving) "저장 중" else "변경 저장", "save", it, ButtonStyle.Filled, busy = saving) { save() } }
        },
    ) {
        Lead("식물 정보 수정", "사진은 성장 기록에서 수정해요.")
        AppCard {
            LabeledField(
                "식물 이름", name, "plant-name", nameError, placeholder = "예: 몬스테라", imeAction = ImeAction.Next,
                onImeAction = { locationFocus.requestFocus() }, enabled = !saving, focus = nameFocus,
            ) { typed ->
                name = typed
                nameError = nameError?.let { nameProblem(typed) }
            }
            LabeledField(
                "장소", location, "plant-location", null, placeholder = "예: 책상 한쪽", helper = "비워 두어도 돼요.",
                onImeAction = { save() }, enabled = !saving, focus = locationFocus,
            ) { location = it }
            if (places.isNotEmpty()) PlaceChips(places, location.trim(), enabled = !saving) { location = it }
        }
        saveError?.let { AnswerNotice(it, "save-error") }
    }
    FocusOnOpen(nameFocus)
}

/** Places of the user's plants ([knownPlaces]), to pick instead of typing. */
@Composable
internal fun PlaceChips(places: List<String>, picked: String?, enabled: Boolean = true, onPick: (String) -> Unit) =
    ChoiceChips(places.mapIndexed { index, place -> Choice(place, place, "place-$index") }, picked, enabled, onPick)
