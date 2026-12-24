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
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.LabeledField
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.leaveGuard
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.PlantInput
import app.leafdam.ui.parsePlantInput
import kotlinx.coroutines.launch

private class LoadedPlant(val plant: Plant?)

@Composable
internal fun EditPlantForm(plantId: Long, plants: PlantRepository, navigator: ScreenNavigator) {
    val title = "이름·장소 수정"
    val loaded = produceState<LoadedPlant?>(null, plantId) { value = LoadedPlant(plants.get(plantId)) }.value
    val plant = loaded?.plant
    if (plant == null) {
        ScreenScaffold(title, onBack = navigator::back, loading = loaded == null) { Gone(PLANT_GONE, navigator) }
    } else {
        PlantForm(title, plant, onSave = { plants.update(plant.copy(name = it.name, location = it.location)) }, navigator)
    }
}

@Composable
internal fun PlantForm(title: String, initial: Plant?, onSave: suspend (PlantInput.Valid) -> Unit, navigator: ScreenNavigator) {
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var location by rememberSaveable { mutableStateOf(initial?.location ?: "") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val nameFocus = remember { FocusRequester() }
    val locationFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current
    val changed = name != (initial?.name ?: "") || location != (initial?.location ?: "")
    val leave = leaveGuard(changed, saving, navigator::back)

    fun save() {
        if (saving) return // a second tap before recomposition must not add a second plant
        when (val input = parsePlantInput(name, location)) {
            PlantInput.BlankName -> {
                nameError = ERROR_BLANK_NAME
                nameFocus.requestFocus()
            }
            is PlantInput.Valid -> {
                saving = true
                scope.launch {
                    saveError = messageOf {
                        onSave(input)
                        null
                    }
                    if (saveError == null) {
                        snackbars.show(if (initial == null) "식물을 추가했어요." else "이름과 장소를 저장했어요.")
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
        bottomBar = { MainActionBar { ActionButton(if (saving) "저장 중" else "저장", "save", it, ButtonStyle.Filled, busy = saving) { save() } } },
    ) {
        AppCard {
            LabeledField(
                "식물 이름", name, "plant-name", nameError, placeholder = "예) 거실 몬스테라", imeAction = ImeAction.Next,
                onImeAction = { locationFocus.requestFocus() }, enabled = !saving, focus = nameFocus,
            ) {
                name = it
                nameError = null
            }
            LabeledField(
                "장소", location, "plant-location", null, placeholder = "예) 거실 창가", helper = "비워 두어도 돼요.",
                onImeAction = { save() }, enabled = !saving, focus = locationFocus,
            ) { location = it }
        }
        saveError?.let { StatusLine(it, "save-error", failed = true) }
    }
    FocusOnOpen(nameFocus)
}
