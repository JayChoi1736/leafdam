package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.schedule.DueStatus
import app.leafdam.schedule.TodayTask
import app.leafdam.schedule.dueStatus
import app.leafdam.schedule.epochDayAt
import app.leafdam.schedule.todayTasks
import app.leafdam.ui.ERROR_BLANK_NAME
import app.leafdam.ui.PlantInput
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.parsePlantInput
import app.leafdam.ui.parseScheduleInput
import app.leafdam.ui.relativeDueLabel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

const val APP_NAME = "잎담"
const val APP_ROOT_TAG = "app-root"

/**
 * Where "today" comes from. WD-1: the device's current zone, read again every time a screen
 * loads. Tests swap in a fixed instant and zone.
 */
class AppClock(val nowMillis: () -> Long, val zone: () -> TimeZone) {
    fun todayEpochDay(): Long = epochDayAt(nowMillis(), zone())

    companion object {
        val System = AppClock({ Clock.System.now().toEpochMilliseconds() }, { TimeZone.currentSystemDefault() })
    }
}

sealed interface Screen {
    data object Home : Screen
    data object AddPlant : Screen
    data class PlantDetail(val plantId: Long) : Screen
    data class EditPlant(val plantId: Long) : Screen
    data class EditSchedule(val plantId: Long) : Screen
}

/** Back stack of screens. Survives configuration changes (font scale, rotation) through [Saver]. */
class Navigator(initial: List<Screen> = listOf(Screen.Home)) {
    var stack by mutableStateOf(initial)
        private set
    val current: Screen get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1

    fun open(screen: Screen) {
        stack = stack + screen
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        stack = stack.dropLast(1)
        return true
    }

    companion object {
        val Saver = listSaver<Navigator, String>(
            save = { navigator -> navigator.stack.map(::encode) },
            restore = { saved -> Navigator(saved.map(::decode)) },
        )

        private fun encode(screen: Screen): String = when (screen) {
            Screen.Home -> "home"
            Screen.AddPlant -> "add"
            is Screen.PlantDetail -> "detail:${screen.plantId}"
            is Screen.EditPlant -> "edit:${screen.plantId}"
            is Screen.EditSchedule -> "schedule:${screen.plantId}"
        }

        private fun decode(value: String): Screen {
            val id = value.substringAfter(':', "").toLongOrNull()
            return when {
                value == "add" -> Screen.AddPlant
                value.startsWith("detail:") && id != null -> Screen.PlantDetail(id)
                value.startsWith("edit:") && id != null -> Screen.EditPlant(id)
                value.startsWith("schedule:") && id != null -> Screen.EditSchedule(id)
                else -> Screen.Home
            }
        }
    }
}

private val Green = Color(0xFF2E6B30)
private val TextColor = Color(0xFF1B1B1B)
private val SecondaryText = Color(0xFF4A4A4A)
private val ErrorColor = Color(0xFFB00020)
private val Outline = Color(0xFF8A8A8A)
private val Shape = RoundedCornerShape(8.dp)

private val TitleStyle = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextColor)
private val SectionStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
private val BodyStyle = TextStyle(fontSize = 16.sp, color = TextColor)
private val SecondaryStyle = TextStyle(fontSize = 15.sp, color = SecondaryText)
private val ErrorStyle = TextStyle(fontSize = 15.sp, color = ErrorColor)

/**
 * The local plant screens: today's list and plants, plant add/edit, plant detail, schedule edit.
 * Every screen reloads from [database] when it opens and whenever [refreshKey] changes (the
 * activity bumps it on each resume), so "today" follows the current zone after returning to
 * the app. Recomputing while the screen stays open (WD-7) is not decided and not done here.
 */
@Composable
fun App(database: LeafdamDatabase, navigator: Navigator, clock: AppClock, refreshKey: Int) {
    val plants = remember(database) { PlantRepository(database) }
    val schedules = remember(database) { WateringScheduleRepository(database) }
    Box(
        modifier = Modifier.fillMaxSize().background(Color.White).windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag(APP_ROOT_TAG),
    ) {
        when (val screen = navigator.current) {
            Screen.Home -> HomeScreen(plants, schedules, clock, refreshKey, navigator)
            Screen.AddPlant -> PlantForm(
                title = "식물 추가",
                initial = null,
                onSave = { plants.add(it.name, it.location) },
                navigator = navigator,
            )
            is Screen.PlantDetail -> PlantDetailScreen(screen.plantId, plants, schedules, clock, refreshKey, navigator)
            is Screen.EditPlant -> {
                val plant = produceState<Plant?>(null, screen.plantId) { value = plants.get(screen.plantId) }.value
                if (plant != null) {
                    PlantForm(
                        title = "이름·장소 수정",
                        initial = plant,
                        onSave = { plants.update(plant.copy(name = it.name, location = it.location)) },
                        navigator = navigator,
                    )
                }
            }
            is Screen.EditSchedule -> ScheduleForm(screen.plantId, plants, schedules, clock, navigator)
        }
    }
}

private data class HomeData(
    val today: Long,
    val plants: List<Plant>,
    val schedules: Map<Long, WateringSchedule>,
    val tasks: List<TodayTask>,
)

@Composable
private fun HomeScreen(
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    clock: AppClock,
    refreshKey: Int,
    navigator: Navigator,
) {
    val data = produceState<HomeData?>(null, refreshKey) {
        val allPlants = plants.getAll()
        val allSchedules = schedules.getAll()
        val today = clock.todayEpochDay()
        value = HomeData(today, allPlants, allSchedules.associateBy { it.plantId }, todayTasks(allPlants, allSchedules, today))
    }.value
    ScreenColumn {
        Title(APP_NAME)
        if (data == null) return@ScreenColumn
        Section("오늘 할 일 · ${formatEpochDay(data.today)}")
        if (data.tasks.isEmpty()) {
            BasicText("오늘 물 줄 식물이 없어요.", Modifier.testTag("today-empty"), style = SecondaryStyle)
        }
        data.tasks.forEach { task ->
            val due = task.schedule.nextDueEpochDay
            val overdue = task.status == DueStatus.OVERDUE
            Card("today-item-${task.plant.id}", onClick = { navigator.open(Screen.PlantDetail(task.plant.id)) }) {
                BasicText(task.plant.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                BasicText(
                    "물주기 ${if (overdue) "연체" else "오늘"} · ${formatEpochDay(due)} (${relativeDueLabel(due, data.today)})",
                    style = if (overdue) ErrorStyle else BodyStyle,
                )
            }
        }
        Section("내 식물")
        if (data.plants.isEmpty()) {
            BasicText("아직 등록한 식물이 없어요. '식물 추가'로 시작해 보세요.", Modifier.testTag("plants-empty"), style = SecondaryStyle)
        }
        data.plants.forEach { plant ->
            Card("plant-item-${plant.id}", onClick = { navigator.open(Screen.PlantDetail(plant.id)) }) {
                BasicText(plant.name, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
                plant.location?.let { BasicText("장소: $it", style = SecondaryStyle) }
                val schedule = data.schedules[plant.id]
                BasicText(
                    if (schedule == null) {
                        "물주기 일정 없음"
                    } else {
                        val due = schedule.nextDueEpochDay
                        "다음 물주기 ${formatEpochDay(due)} (${relativeDueLabel(due, data.today)})"
                    },
                    style = SecondaryStyle,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionButton("식물 추가", "add-plant", primary = true) { navigator.open(Screen.AddPlant) }
    }
}

private data class DetailData(val today: Long, val plant: Plant?, val schedule: WateringSchedule?)

@Composable
private fun PlantDetailScreen(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    clock: AppClock,
    refreshKey: Int,
    navigator: Navigator,
) {
    val data = produceState<DetailData?>(null, plantId, refreshKey) {
        value = DetailData(clock.todayEpochDay(), plants.get(plantId), schedules.scheduleFor(plantId))
    }.value
    ScreenColumn {
        if (data == null) return@ScreenColumn
        val plant = data.plant
        if (plant == null) {
            Title("식물을 찾을 수 없어요")
        } else {
            Title(plant.name, Modifier.testTag("detail-name"))
            BasicText("장소: ${plant.location ?: "입력 안 함"}", Modifier.testTag("detail-location"), style = BodyStyle)
            Section("물주기 일정")
            val schedule = data.schedule
            if (schedule == null) {
                BasicText("물주기 일정이 아직 없어요.", Modifier.testTag("detail-no-schedule"), style = SecondaryStyle)
            } else {
                val due = schedule.nextDueEpochDay
                BasicText("주기: ${schedule.intervalDays}일마다", Modifier.testTag("detail-interval"), style = BodyStyle)
                BasicText(
                    "다음 물주기: ${formatEpochDay(due)} (${relativeDueLabel(due, data.today)})",
                    Modifier.testTag("detail-next-due"),
                    style = if (schedule.dueStatus(data.today) == DueStatus.OVERDUE) ErrorStyle else BodyStyle,
                )
            }
            Spacer(Modifier.height(8.dp))
            ActionButton("이름·장소 수정", "edit-plant") { navigator.open(Screen.EditPlant(plantId)) }
            ActionButton(if (schedule == null) "물주기 일정 설정" else "물주기 일정 수정", "edit-schedule") {
                navigator.open(Screen.EditSchedule(plantId))
            }
        }
        ActionButton("목록으로", "back") { navigator.back() }
    }
}

@Composable
private fun PlantForm(title: String, initial: Plant?, onSave: suspend (PlantInput.Valid) -> Unit, navigator: Navigator) {
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var location by rememberSaveable { mutableStateOf(initial?.location ?: "") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenColumn {
        Title(title)
        LabeledField("식물 이름 (필수)", name, "plant-name", nameError) {
            name = it
            nameError = null
        }
        LabeledField("장소 (선택, 예: 거실 창가)", location, "plant-location", null) { location = it }
        saveError?.let { BasicText(it, style = ErrorStyle) }
        ActionButton("저장", "save", enabled = !saving, primary = true) {
            if (saving) return@ActionButton // a second tap before recomposition must not add a second plant
            when (val input = parsePlantInput(name, location)) {
                PlantInput.BlankName -> nameError = ERROR_BLANK_NAME
                is PlantInput.Valid -> {
                    saving = true
                    scope.launch {
                        try {
                            onSave(input)
                            navigator.back()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            saveError = "저장하지 못했어요. 다시 시도해 주세요."
                            saving = false
                        }
                    }
                }
            }
        }
        ActionButton("취소", "cancel") { navigator.back() }
    }
}

private data class ScheduleFormData(val today: Long, val plant: Plant?, val schedule: WateringSchedule?)

@Composable
private fun ScheduleForm(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    clock: AppClock,
    navigator: Navigator,
) {
    val data = produceState<ScheduleFormData?>(null, plantId) {
        value = ScheduleFormData(clock.todayEpochDay(), plants.get(plantId), schedules.scheduleFor(plantId))
    }.value ?: return
    val existing = data.schedule
    var interval by rememberSaveable { mutableStateOf(existing?.intervalDays?.toString() ?: "") }
    var nextIn by rememberSaveable { mutableStateOf("") }
    var intervalError by rememberSaveable { mutableStateOf<String?>(null) }
    var nextInError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenColumn {
        Title(if (existing == null) "물주기 일정 설정" else "물주기 일정 수정")
        data.plant?.let { BasicText(it.name, style = BodyStyle) }
        LabeledField("물주기 주기 (며칠마다)", interval, "schedule-interval", intervalError, KeyboardType.Number) {
            interval = it
            intervalError = null
        }
        LabeledField(
            if (existing == null) "다음 물주기까지 남은 날 (0 = 오늘)" else "다음 물주기까지 남은 날 (0 = 오늘, 비우면 유지)",
            nextIn,
            "schedule-next-in",
            nextInError,
            KeyboardType.Number,
        ) {
            nextIn = it
            nextInError = null
        }
        if (existing != null) {
            val due = existing.nextDueEpochDay
            BasicText(
                "현재 다음 물주기: ${formatEpochDay(due)} (${relativeDueLabel(due, data.today)})",
                Modifier.testTag("schedule-current"),
                style = SecondaryStyle,
            )
        }
        saveError?.let { BasicText(it, style = ErrorStyle) }
        ActionButton("저장", "save", enabled = !saving, primary = true) {
            if (saving) return@ActionButton
            val result = parseScheduleInput(interval, nextIn, hasSchedule = existing != null)
            intervalError = result.intervalError
            nextInError = result.nextInError
            val input = result.input ?: return@ActionButton
            saving = true
            scope.launch {
                try {
                    // Today at the moment of saving, in the current zone (WD-1), plus whole calendar days (WR-1).
                    val nextDue = input.daysUntilNext?.let { clock.todayEpochDay() + it } ?: existing!!.nextDueEpochDay
                    schedules.save(WateringSchedule(plantId, input.intervalDays, nextDue))
                    navigator.back()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    saveError = "저장하지 못했어요. 다시 시도해 주세요."
                    saving = false
                }
            }
        }
        ActionButton("취소", "cancel") { navigator.back() }
    }
}

@Composable
private fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun Title(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier.semantics { heading() }, style = TitleStyle)
}

@Composable
private fun Section(text: String) {
    BasicText(text, Modifier.padding(top = 12.dp).semantics { heading() }, style = SectionStyle)
}

@Composable
private fun Card(tag: String, onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).border(1.dp, Outline, Shape)
            .clickable(role = Role.Button, onClickLabel = "상세 보기", onClick = onClick)
            .padding(12.dp).testTag(tag),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
private fun ActionButton(text: String, tag: String, enabled: Boolean = true, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            .background(if (primary) Green else Color.White, Shape).border(1.dp, Green, Shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text, style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold, color = if (primary) Color.White else Green))
    }
}

@Composable
private fun LabeledField(
    label: String,
    value: String,
    tag: String,
    error: String?,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(label, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                .border(if (error != null) 2.dp else 1.dp, if (error != null) ErrorColor else Outline, Shape)
                .padding(12.dp)
                .semantics {
                    contentDescription = label
                    if (error != null) error(error)
                }
                .testTag(tag),
            textStyle = BodyStyle,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        )
        error?.let { BasicText(it, Modifier.testTag("$tag-error"), style = ErrorStyle) }
    }
}
