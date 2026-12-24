package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.dp
import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSameDay
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.DeleteRepeatResult
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantDeleteResult
import app.leafdam.data.PlantRepository
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DialogAction
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.Notice
import app.leafdam.design.PHOTO_SIDE
import app.leafdam.design.PhotoView
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Corners
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_delete
import app.leafdam.resources.leafdam_ic_edit
import app.leafdam.resources.leafdam_ic_fertilizer
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_ic_repot
import app.leafdam.resources.leafdam_ic_water
import app.leafdam.ui.MESSAGE_NOT_A_REPEAT
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_NOT_FETCHED
import app.leafdam.ui.MESSAGE_PLANT_WAITS_FOR_CONFLICT
import app.leafdam.ui.MESSAGE_REPEAT_WAITS_FOR_CONFLICT
import app.leafdam.ui.careCancelQuestion
import app.leafdam.ui.careHistoryLine
import app.leafdam.ui.careLabel
import app.leafdam.ui.careSameDayDeleteQuestion
import app.leafdam.ui.careSameDayNotice
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.dateText
import app.leafdam.ui.editMessage
import app.leafdam.ui.growthSummary
import app.leafdam.ui.historyLine
import app.leafdam.ui.kindLabel
import app.leafdam.ui.nextDueText
import app.leafdam.ui.objectParticle
import app.leafdam.ui.photoRetryable
import app.leafdam.ui.photoSyncLabel
import app.leafdam.ui.plantDeleteQuestion
import app.leafdam.ui.sameDayDeleteQuestion
import app.leafdam.ui.sameDayNotice
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource

private data class DetailData(
    val plant: Plant?,
    val schedule: WateringSchedule?,
    val history: List<WateringEvent>,
    val sameDay: List<SameDayCompletions>,
    val editable: WateringEvent?,
    val growth: List<GrowthRecord>,
    val careSchedules: Map<CareType, CareSchedule>,
    /** Newest first. */
    val careHistory: List<CareCompletion>,
    val careSameDay: List<CareSameDay>,
    val cancelable: Map<CareType, CareCompletion>,
)

private enum class Question { DELETE_WATERING_REPEAT, DELETE_CARE_REPEAT, CANCEL_CARE, DELETE_PLANT }

private class Refusal(val question: Question, val reason: String)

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
    clock: AppClock,
) {
    var reload by remember { mutableIntStateOf(0) }
    val data = produceState<DetailData?>(null, plantId, refreshKey, reload) {
        value = DetailData(
            plants.get(plantId),
            schedules.scheduleFor(plantId),
            watering.historyFor(plantId).asReversed(),
            watering.sameDayCompletionsFor(plantId),
            watering.editableEvent(plantId),
            growth.recordsFor(plantId),
            CareType.entries.mapNotNull { type -> care.scheduleFor(plantId, type)?.let { type to it } }.toMap(),
            care.historyFor(plantId).asReversed(),
            care.sameDayFor(plantId),
            CareType.entries.mapNotNull { type -> care.cancelable(plantId, type)?.let { type to it } }.toMap(),
        )
    }.value
    // CF-1, CF-2, CF-3: records of this plant that wait for the user's pick, read again whenever the queue changes.
    // Only a plant with a conflict line is read at all, so the usual screen costs no extra query.
    val hasConflict = sync.anyOfPlant(plantId) == SyncState.CONFLICT
    val conflictCount = produceState(0, plantId, refreshKey, sync) {
        value = if (hasConflict) conflicts.forPlant(plantId).size + deletes.forPlant(plantId).size else 0
    }.value
    var question by rememberSaveable { mutableStateOf<Question?>(null) }
    var questionId by rememberSaveable { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<Refusal?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    fun ask(about: Question, id: String? = null) {
        question = about
        questionId = id
        refused = null
    }

    /** Runs what the open question was about; [change] answers why nothing changed, or null. */
    fun confirm(done: String, change: suspend () -> String?) {
        val asked = question ?: return
        if (busy) return
        busy = true
        scope.launch {
            val problem = messageOf(change)
            question = null
            busy = false
            if (problem == null) snackbars.show(done) else refused = Refusal(asked, problem)
            reload++
        }
    }

    fun repeatMessage(result: DeleteRepeatResult): String? = when (result) {
        DeleteRepeatResult.DELETED -> null
        DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
        DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
    }

    fun deletePlant(plant: Plant) {
        if (busy) return
        busy = true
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
            question = null
            busy = false
            if (gone) {
                snackbars.show("${plant.name}${objectParticle(plant.name)} 삭제했어요.")
                navigator.showPlants()
            } else {
                if (problem != null) refused = Refusal(Question.DELETE_PLANT, problem)
                reload++
            }
        }
    }

    @Composable
    fun RefusalLine(tag: String, vararg about: Question) {
        refused?.takeIf { it.question in about }?.let { StatusLine(it.reason, tag, failed = true) }
    }

    ScreenScaffold("식물 상세", onBack = navigator::back, loading = data == null) {
        if (data == null) return@ScreenScaffold
        val plant = data.plant
        if (plant == null) {
            Gone(PLANT_GONE, navigator)
            return@ScreenScaffold
        }
        val cover = data.growth.firstNotNullOfOrNull { it.photo?.id }
        PlantPicture(plantId, cover, photos, refreshKey, Modifier.fillMaxWidth().height(220.dp), Corners.frame, PHOTO_SIDE)
        Lead(plant.name, plant.location ?: "장소를 정하지 않았어요", titleTag = "detail-name", supportingTag = "detail-location")
        SyncLine(sync.plant(plantId), "sync-detail-plant")
        if (conflictCount > 0) {
            Notice("다른 기기에서도 바뀐 기록이 있어요.", Res.drawable.leafdam_ic_info, problem = true) {
                ActionButton(conflictButtonLabel(conflictCount), "open-conflicts", style = ButtonStyle.Outlined) { navigator.open(Screen.Conflicts(plantId)) }
            }
        }
        ActionButton("이름·장소 수정", "edit-plant", Modifier.fillMaxWidth(), ButtonStyle.Outlined, Res.drawable.leafdam_ic_edit) {
            navigator.open(Screen.EditPlant(plantId))
        }

        SectionHead("돌볼 날")
        val schedule = data.schedule
        ScheduleCard(
            Res.drawable.leafdam_ic_water, "물주기", schedule?.intervalDays, schedule?.nextDueEpochDay, today,
            dueTag = if (schedule == null) "detail-no-schedule" else "detail-next-due", intervalTag = "detail-interval", editTag = "edit-schedule",
            main = true, sync = { SyncLine(sync.schedule(plantId), "sync-schedule") },
        ) { navigator.open(Screen.EditSchedule(plantId)) }
        for (type in CareType.entries) {
            val saved = data.careSchedules[type]
            ScheduleCard(
                careIcon(type), careLabel(type), saved?.intervalDays, saved?.nextDueEpochDay, today,
                dueTag = "detail-care-${type.stored}", intervalTag = "detail-care-interval-${type.stored}", editTag = "edit-care-${type.stored}",
                main = false, sync = { SyncLine(sync.careSchedule(plantId, type), "sync-care-schedule-${type.stored}") },
            ) { navigator.open(Screen.EditCareSchedule(plantId, type)) }
        }
        ActionButton("관리 주기 제안 받기", "open-suggestions", Modifier.fillMaxWidth(), ButtonStyle.Outlined) { navigator.open(Screen.Suggestions(plantId)) }

        SectionHead("성장 기록")
        if (data.growth.isEmpty()) AppCard { AppText("아직 성장 기록이 없어요.", Modifier.tagged("growth-empty"), TextRole.Supporting) }
        data.growth.forEachIndexed { index, record ->
            val photo = record.photo
            val photoStatus = photo?.let { sync.photo(it.id) }
            AppCard(tag = "growth-$index", onClick = { navigator.open(Screen.EditGrowth(plantId, record.id)) }, clickLabel = "수정하기") {
                if (photo != null) {
                    val onServer = sync.photoOnServer(photo.id)
                    PhotoView(
                        photos,
                        photo.id,
                        "${dateText(record.epochDay, today.epochDay)} ${plant.name} 성장 사진",
                        "growth-photo-$index",
                        refreshKey,
                        missingMessage = if (onServer) MESSAGE_PHOTO_NOT_FETCHED else MESSAGE_PHOTO_MISSING,
                        missingRole = if (onServer) TextRole.Supporting else TextRole.Error,
                    )
                }
                AppText(growthSummary(record, today), role = TextRole.Strong)
                if (record.memo.isNotEmpty()) AppText(record.memo)
                // The photo's way to the server is shown apart from the record's (P-1, P-4).
                photoStatus?.let { StatusLine(photoSyncLabel(it), "photo-sync-$index", failed = it.state != SyncState.WAITING) }
                SyncLine(sync.growthRecord(record.id), "sync-growth-$index")
            }
            if (photo != null && photoStatus != null && photoRetryable(photoStatus)) {
                ActionButton("사진 다시 올리기", "retry-photo-$index", Modifier.fillMaxWidth(), ButtonStyle.Outlined) {
                    scope.launch { unsent.retryPhoto(photo.id) }
                }
            }
        }
        ActionButton("성장 기록 쓰기", "add-growth", Modifier.fillMaxWidth(), ButtonStyle.Outlined) { navigator.open(Screen.EditGrowth(plantId, null)) }

        SectionHead("물주기 이력")
        AppCard {
            if (data.history.isEmpty()) AppText("아직 기록이 없어요.", Modifier.tagged("history-empty"), TextRole.Supporting)
            data.history.forEachIndexed { index, event ->
                HistoryRow(Res.drawable.leafdam_ic_water, historyLine(event, today), "history-$index", event.isCanceled)
                SyncLine(sync.event(event.id), "sync-history-$index")
            }
            // CF-4: both completions stay; the user may delete one of them.
            data.sameDay.forEachIndexed { index, day ->
                RepeatNotice(sameDayNotice(day, today), "same-day-$index", "delete-repeat-$index", !busy) {
                    ask(Question.DELETE_WATERING_REPEAT, day.repeat.id)
                }
            }
            RefusalLine("repeat-message", Question.DELETE_WATERING_REPEAT)
            data.editable?.let { event ->
                ActionButton("최근 ${kindLabel(event.kind)} 기록 정정·취소", "edit-event") { navigator.open(Screen.EditEvent(plantId)) }
            }
        }

        SectionHead("비료·분갈이 이력")
        AppCard {
            if (data.careHistory.isEmpty()) AppText("아직 기록이 없어요.", Modifier.tagged("care-history-empty"), TextRole.Supporting)
            data.careHistory.forEachIndexed { index, completion ->
                HistoryRow(careIcon(completion.type), careHistoryLine(completion, today), "care-history-$index", completion.isCanceled)
                SyncLine(sync.careCompletion(completion.id), "sync-care-history-$index")
            }
            data.careSameDay.forEachIndexed { index, day ->
                RepeatNotice(careSameDayNotice(day, today), "care-same-day-$index", "care-delete-repeat-$index", !busy) {
                    ask(Question.DELETE_CARE_REPEAT, day.repeat.id)
                }
            }
            for ((type, completion) in data.cancelable) {
                ActionButton("최근 ${careLabel(type)} 완료 취소", "cancel-care-${type.stored}", enabled = !busy) { ask(Question.CANCEL_CARE, completion.id) }
            }
            RefusalLine("care-message", Question.DELETE_CARE_REPEAT, Question.CANCEL_CARE)
        }

        // CF-3: the plant goes with everything under it, here and on the account's other devices.
        ActionButton("식물 삭제", "delete-plant", Modifier.fillMaxWidth(), ButtonStyle.Destructive, Res.drawable.leafdam_ic_delete, enabled = !busy) {
            ask(Question.DELETE_PLANT)
        }
        RefusalLine("plant-message", Question.DELETE_PLANT)

        val dismiss = { question = null }
        when (question) {
            null -> Unit
            Question.DELETE_WATERING_REPEAT -> data.sameDay.firstOrNull { it.repeat.id == questionId }?.let { day ->
                ConfirmDialog(
                    "중복 기록 지우기",
                    sameDayDeleteQuestion(day, today),
                    DialogAction("한 건 지우기", "confirm-delete-repeat") {
                        confirm("중복 기록 1건을 지웠어요.") { repeatMessage(watering.deleteRepeat(day.repeat.id)) }
                    },
                    DialogAction("그만두기", "dismiss-delete-repeat", dismiss),
                    textTag = "delete-repeat-question",
                    busy = busy,
                )
            }
            Question.DELETE_CARE_REPEAT -> data.careSameDay.firstOrNull { it.repeat.id == questionId }?.let { day ->
                ConfirmDialog(
                    "중복 기록 지우기",
                    careSameDayDeleteQuestion(day, today),
                    DialogAction("한 건 지우기", "confirm-care-delete-repeat") {
                        confirm("중복 기록 1건을 지웠어요.") { repeatMessage(care.deleteRepeat(day.repeat.id)) }
                    },
                    DialogAction("그만두기", "dismiss-care-delete-repeat", dismiss),
                    textTag = "care-delete-repeat-question",
                    busy = busy,
                )
            }
            Question.CANCEL_CARE -> data.cancelable.entries.firstOrNull { it.value.id == questionId }?.let { (type, completion) ->
                val currentDue = data.careSchedules[type]?.nextDueEpochDay ?: return@let
                ConfirmDialog(
                    "${careLabel(type)} 완료 취소",
                    careCancelQuestion(completion, currentDue, today),
                    DialogAction("완료 취소하기", "confirm-care-cancel") {
                        confirm("${careLabel(type)} 완료를 취소했어요.") { editMessage(care.cancel(completion.id, clock.nowMillis())) }
                    },
                    DialogAction("그만두기", "dismiss-care-cancel", dismiss),
                    textTag = "care-cancel-question",
                    destructive = false,
                    busy = busy,
                )
            }
            Question.DELETE_PLANT -> ConfirmDialog(
                "${plant.name}${objectParticle(plant.name)} 삭제할까요?",
                plantDeleteQuestion(plant.name),
                DialogAction("식물 삭제하기", "confirm-delete-plant") { deletePlant(plant) },
                DialogAction("그만두기", "dismiss-delete-plant", dismiss),
                textTag = "delete-plant-question",
                busy = busy,
            )
        }
    }
}

private fun careIcon(type: CareType): DrawableResource = when (type) {
    CareType.FERTILIZING -> Res.drawable.leafdam_ic_fertilizer
    CareType.REPOTTING -> Res.drawable.leafdam_ic_repot
}

/** One kind of care: when it is next, how often, and the way to change that. [main] has the screen's filled button. */
@Composable
private fun ScheduleCard(
    icon: DrawableResource,
    label: String,
    intervalDays: Int?,
    due: Long?,
    today: Today,
    dueTag: String,
    intervalTag: String,
    editTag: String,
    main: Boolean,
    sync: @Composable () -> Unit,
    onEdit: () -> Unit,
) {
    AppCard {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
            AppIcon(icon, tint = MaterialTheme.colorScheme.primary)
            AppText(label, Modifier.weight(1f), TextRole.Strong)
            if (intervalDays != null) Badge("${intervalDays}일마다", tag = intervalTag)
        }
        if (due == null) {
            AppText("$label 일정이 없어요.", Modifier.tagged(dueTag), TextRole.Supporting)
        } else {
            AppText(nextDueText(label, due, today.epochDay), Modifier.tagged(dueTag), TextRole.Title)
        }
        sync()
        ActionButton(
            if (due == null) "$label 일정 설정" else "$label 일정 수정",
            editTag,
            Modifier.fillMaxWidth(),
            if (main) ButtonStyle.Filled else ButtonStyle.Outlined,
            onClick = onEdit,
        )
    }
}

@Composable
private fun HistoryRow(icon: DrawableResource, line: String, tag: String, canceled: Boolean) {
    val color = if (canceled) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md)) {
        AppIcon(icon, tint = if (canceled) color else MaterialTheme.colorScheme.primary)
        AppText(line, Modifier.weight(1f).tagged(tag), color = color)
    }
}

/** CF-4: a day with more than one completion, and the way to delete one of them. */
@Composable
private fun RepeatNotice(text: String, tag: String, deleteTag: String, enabled: Boolean, onDelete: () -> Unit) {
    AppText(text, Modifier.tagged(tag), TextRole.Strong)
    ActionButton("하나 지우기", deleteTag, style = ButtonStyle.Destructive, enabled = enabled, onClick = onDelete)
}
