package app.leafdam

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import app.leafdam.ui.MESSAGE_NOT_A_REPEAT
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_NOT_FETCHED
import app.leafdam.ui.MESSAGE_PLANT_WAITS_FOR_CONFLICT
import app.leafdam.ui.MESSAGE_REPEAT_WAITS_FOR_CONFLICT
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.careCancelQuestion
import app.leafdam.ui.careHistoryLine
import app.leafdam.ui.careLabel
import app.leafdam.ui.careSameDayDeleteQuestion
import app.leafdam.ui.careSameDayNotice
import app.leafdam.ui.conflictButtonLabel
import app.leafdam.ui.editMessage
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.growthSummary
import app.leafdam.ui.historyLine
import app.leafdam.ui.kindLabel
import app.leafdam.ui.photoRetryable
import app.leafdam.ui.photoSyncLabel
import app.leafdam.ui.plantDeleteQuestion
import app.leafdam.ui.relativeDueLabel
import app.leafdam.ui.sameDayDeleteQuestion
import app.leafdam.ui.sameDayNotice
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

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

/** Which control gets the screen's one filled button; open questions come first, in screen order. */
private enum class DetailEmphasis { WATERING_QUESTION, CARE_QUESTION, DELETE_QUESTION, EDIT_SCHEDULE }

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
    navigator: Navigator,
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
    var pendingRepeat by rememberSaveable { mutableStateOf<String?>(null) }
    var repeatMessage by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var askDeletePlant by rememberSaveable { mutableStateOf(false) }
    var plantMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun deletePlant() {
        if (deleting) return
        deleting = true
        scope.launch {
            plantMessage = try {
                when (val result = plants.delete(plantId)) {
                    is PlantDeleteResult.Deleted -> {
                        result.photoIds.forEach { photos.delete(it) }
                        navigator.showHome()
                        null
                    }
                    PlantDeleteResult.WaitsForConflict -> MESSAGE_PLANT_WAITS_FOR_CONFLICT
                    PlantDeleteResult.NotFound -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            askDeletePlant = false
            deleting = false
            reload++
        }
    }

    fun deleteRepeat(eventId: String) {
        if (deleting) return
        deleting = true
        scope.launch {
            repeatMessage = try {
                when (watering.deleteRepeat(eventId)) {
                    DeleteRepeatResult.DELETED -> null
                    DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
                    DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            pendingRepeat = null
            deleting = false
            reload++
        }
    }

    // Fertilizing and repotting: one question open at a time, for a same-day repeat or the latest completion.
    var pendingCareRepeat by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCareCancel by rememberSaveable { mutableStateOf<String?>(null) }
    var careMessage by remember { mutableStateOf<String?>(null) }

    fun changeCare(change: suspend () -> String?) {
        if (deleting) return
        deleting = true
        scope.launch {
            careMessage = try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MESSAGE_SAVE_FAILED
            }
            pendingCareRepeat = null
            pendingCareCancel = null
            deleting = false
            reload++
        }
    }

    ScreenColumn {
        if (data == null) return@ScreenColumn
        val plant = data.plant
        if (plant == null) {
            Title("식물을 찾을 수 없어요")
        } else {
            // Judged by the questions actually on screen, so a pending id whose record is gone costs no emphasis.
            val emphasis = when {
                data.sameDay.any { it.repeat.id == pendingRepeat } -> DetailEmphasis.WATERING_QUESTION
                data.careSameDay.any { it.repeat.id == pendingCareRepeat } ||
                    data.cancelable.any { (type, completion) ->
                        completion.id == pendingCareCancel && type in data.careSchedules
                    } -> DetailEmphasis.CARE_QUESTION
                askDeletePlant -> DetailEmphasis.DELETE_QUESTION
                else -> DetailEmphasis.EDIT_SCHEDULE
            }
            Title(plant.name, Modifier.testTag("detail-name"))
            AppText("장소: ${plant.location ?: "입력 안 함"}", Modifier.testTag("detail-location"))
            SyncLine(sync.plant(plantId), "sync-detail-plant")
            if (conflictCount > 0) {
                ActionButton(conflictButtonLabel(conflictCount), "open-conflicts") {
                    navigator.open(Screen.Conflicts(plantId))
                }
            }
            Section("물주기 일정")
            val schedule = data.schedule
            if (schedule == null) {
                AppText("물주기 일정이 없어요.", Modifier.testTag("detail-no-schedule"), TextRole.Supporting)
            } else {
                val due = schedule.nextDueEpochDay
                AppText("주기: ${schedule.intervalDays}일마다", Modifier.testTag("detail-interval"))
                AppText(
                    "다음 물주기: ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                    Modifier.testTag("detail-next-due"),
                )
                SyncLine(sync.schedule(plantId), "sync-schedule")
            }
            Spacer(Modifier.height(Spacing.sm))
            ActionButton("이름·장소 수정", "edit-plant") { navigator.open(Screen.EditPlant(plantId)) }
            ActionButton(
                if (schedule == null) "물주기 일정 설정" else "물주기 일정 수정",
                "edit-schedule",
                style = if (emphasis == DetailEmphasis.EDIT_SCHEDULE) ButtonStyle.Filled else ButtonStyle.Text,
            ) {
                navigator.open(Screen.EditSchedule(plantId))
            }
            Section("물주기 이력")
            if (data.history.isEmpty()) {
                AppText("기록이 없어요.", Modifier.testTag("history-empty"), TextRole.Supporting)
            }
            data.history.forEachIndexed { index, event ->
                AppText(
                    historyLine(event, today.zone),
                    Modifier.testTag("history-$index"),
                    if (event.isCanceled) TextRole.Supporting else TextRole.Body,
                )
                SyncLine(sync.event(event.id), "sync-history-$index")
            }
            // CF-4: both completions stay; the user may delete one of them.
            data.sameDay.forEachIndexed { index, day ->
                AppText(sameDayNotice(day), Modifier.testTag("same-day-$index"), TextRole.Strong)
                if (pendingRepeat == day.repeat.id) {
                    DeleteQuestion(
                        sameDayDeleteQuestion(day, today.zone),
                        "delete-repeat-question",
                        confirmTag = "confirm-delete-repeat",
                        dismissTag = "dismiss-delete-repeat",
                        emphasized = emphasis == DetailEmphasis.WATERING_QUESTION,
                        enabled = !deleting,
                        onConfirm = { deleteRepeat(day.repeat.id) },
                        onDismiss = { pendingRepeat = null },
                    )
                } else {
                    ActionButton("하나 지우기", "delete-repeat-$index", enabled = !deleting, style = ButtonStyle.Destructive) {
                        pendingRepeat = day.repeat.id
                        repeatMessage = null
                    }
                }
            }
            repeatMessage?.let { AppText(it, Modifier.testTag("repeat-message"), TextRole.Error) }
            data.editable?.let { event ->
                ActionButton("최근 ${kindLabel(event.kind)} 기록 정정·취소", "edit-event") {
                    navigator.open(Screen.EditEvent(plantId))
                }
            }
            CareSections(
                plantId, data, today, sync, navigator,
                pendingRepeat = pendingCareRepeat,
                pendingCancel = pendingCareCancel,
                emphasized = emphasis == DetailEmphasis.CARE_QUESTION,
                message = careMessage,
                enabled = !deleting,
                ask = { repeat, cancel ->
                    pendingCareRepeat = repeat
                    pendingCareCancel = cancel
                    careMessage = null
                },
                deleteRepeat = { id ->
                    changeCare {
                        when (care.deleteRepeat(id)) {
                            DeleteRepeatResult.DELETED -> null
                            DeleteRepeatResult.NOT_A_REPEAT -> MESSAGE_NOT_A_REPEAT
                            DeleteRepeatResult.WAITS_FOR_CONFLICT -> MESSAGE_REPEAT_WAITS_FOR_CONFLICT
                        }
                    }
                },
                cancel = { id -> changeCare { editMessage(care.cancel(id, clock.nowMillis())) } },
            )
            Section("성장 기록")
            if (data.growth.isEmpty()) {
                AppText("성장 기록이 없어요.", Modifier.testTag("growth-empty"), TextRole.Supporting)
            }
            data.growth.forEachIndexed { index, record ->
                val photo = record.photo
                val photoStatus = photo?.let { sync.photo(it.id) }
                ListRow("growth-$index", onClick = { navigator.open(Screen.EditGrowth(plantId, record.id)) }, "수정하기") {
                    AppText(growthSummary(record), role = TextRole.Strong)
                    if (record.memo.isNotEmpty()) AppText(record.memo)
                    if (photo != null) {
                        val onServer = sync.photoOnServer(photo.id)
                        PhotoView(
                            photos,
                            photo.id,
                            "성장 사진 ${formatEpochDay(record.epochDay)}",
                            "growth-photo-$index",
                            refreshKey,
                            missingMessage = if (onServer) MESSAGE_PHOTO_NOT_FETCHED else MESSAGE_PHOTO_MISSING,
                            missingRole = if (onServer) TextRole.Supporting else TextRole.Error,
                        )
                    }
                    // The photo's way to the server is shown apart from the record's (P-1, P-4).
                    photoStatus?.let {
                        StatusLine(photoSyncLabel(it), "photo-sync-$index", failed = it.state != SyncState.WAITING)
                    }
                    SyncLine(sync.growthRecord(record.id), "sync-growth-$index")
                }
                if (photo != null && photoStatus != null && photoRetryable(photoStatus)) {
                    ActionButton("사진 다시 올리기", "retry-photo-$index", style = ButtonStyle.Outlined) {
                        scope.launch { unsent.retryPhoto(photo.id) }
                    }
                }
            }
            ActionButton("성장 기록 쓰기", "add-growth") { navigator.open(Screen.EditGrowth(plantId, null)) }
            // CF-3: the plant goes with everything under it, here and on the account's other devices.
            Section("식물 삭제")
            if (askDeletePlant) {
                DeleteQuestion(
                    plantDeleteQuestion(plant.name),
                    "delete-plant-question",
                    confirmTag = "confirm-delete-plant",
                    dismissTag = "dismiss-delete-plant",
                    emphasized = emphasis == DetailEmphasis.DELETE_QUESTION,
                    enabled = !deleting,
                    onConfirm = { deletePlant() },
                    onDismiss = { askDeletePlant = false },
                )
            } else {
                ActionButton("식물 삭제", "delete-plant", enabled = !deleting, style = ButtonStyle.Destructive) {
                    askDeletePlant = true
                    plantMessage = null
                }
            }
            plantMessage?.let { AppText(it, Modifier.testTag("plant-message"), TextRole.Error) }
        }
        ActionButton("목록으로", "back", style = if (plant == null) ButtonStyle.Filled else ButtonStyle.Text) { navigator.back() }
    }
}

/** An irreversible deletion asked in place: keeping is the emphasized answer while [emphasized]. */
@Composable
private fun DeleteQuestion(
    question: String,
    questionTag: String,
    confirmTag: String,
    dismissTag: String,
    emphasized: Boolean,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    InlineConfirmation(
        question,
        questionTag,
        confirm = Action("지우기", confirmTag, ButtonStyle.Destructive, enabled, onClick = onConfirm),
        dismiss = Action(
            "그만두기",
            dismissTag,
            if (emphasized) ButtonStyle.Filled else ButtonStyle.Outlined,
            enabled,
            onClick = onDismiss,
        ),
    )
}

/**
 * The plant's fertilizing and repotting: each schedule with its way to the form, then the history
 * newest first, CF-4 days with "하나 지우기", and taking back the latest completion of each type.
 * Questions are asked in place: [pendingRepeat] or [pendingCancel] is the completion asked about.
 */
@Composable
private fun CareSections(
    plantId: Long,
    data: DetailData,
    today: Today,
    sync: SyncStatuses,
    navigator: Navigator,
    pendingRepeat: String?,
    pendingCancel: String?,
    emphasized: Boolean,
    message: String?,
    enabled: Boolean,
    ask: (repeat: String?, cancel: String?) -> Unit,
    deleteRepeat: (String) -> Unit,
    cancel: (String) -> Unit,
) {
    Section("비료·분갈이 일정")
    for (type in CareType.entries) {
        val label = careLabel(type)
        val schedule = data.careSchedules[type]
        if (schedule == null) {
            AppText("$label 일정이 없어요.", Modifier.testTag("detail-care-${type.stored}"), TextRole.Supporting)
        } else {
            val due = schedule.nextDueEpochDay
            AppText(
                "$label: ${schedule.intervalDays}일마다 · 다음 ${formatEpochDay(due)} (${relativeDueLabel(due, today.epochDay)})",
                Modifier.testTag("detail-care-${type.stored}"),
            )
            SyncLine(sync.careSchedule(plantId, type), "sync-care-schedule-${type.stored}")
        }
        ActionButton(if (schedule == null) "$label 일정 설정" else "$label 일정 수정", "edit-care-${type.stored}") {
            navigator.open(Screen.EditCareSchedule(plantId, type))
        }
    }
    Section("관리 주기 제안")
    ActionButton("관리 주기 제안 받기", "open-suggestions") { navigator.open(Screen.Suggestions(plantId)) }
    Section("비료·분갈이 이력")
    if (data.careHistory.isEmpty()) {
        AppText("기록이 없어요.", Modifier.testTag("care-history-empty"), TextRole.Supporting)
    }
    data.careHistory.forEachIndexed { index, completion ->
        AppText(
            careHistoryLine(completion),
            Modifier.testTag("care-history-$index"),
            if (completion.isCanceled) TextRole.Supporting else TextRole.Body,
        )
        SyncLine(sync.careCompletion(completion.id), "sync-care-history-$index")
    }
    // CF-4: both completions stay; the user may delete one of them.
    data.careSameDay.forEachIndexed { index, day ->
        AppText(careSameDayNotice(day), Modifier.testTag("care-same-day-$index"), TextRole.Strong)
        if (pendingRepeat == day.repeat.id) {
            DeleteQuestion(
                careSameDayDeleteQuestion(day, today.zone),
                "care-delete-repeat-question",
                confirmTag = "confirm-care-delete-repeat",
                dismissTag = "dismiss-care-delete-repeat",
                emphasized = emphasized,
                enabled = enabled,
                onConfirm = { deleteRepeat(day.repeat.id) },
                onDismiss = { ask(null, null) },
            )
        } else {
            ActionButton("하나 지우기", "care-delete-repeat-$index", enabled = enabled, style = ButtonStyle.Destructive) {
                ask(day.repeat.id, null)
            }
        }
    }
    for ((type, completion) in data.cancelable) {
        val label = careLabel(type)
        val currentDue = data.careSchedules[type]?.nextDueEpochDay
        if (pendingCancel == completion.id && currentDue != null) {
            InlineConfirmation(
                careCancelQuestion(completion, currentDue),
                "care-cancel-question",
                confirm = Action(
                    "취소하기",
                    "confirm-care-cancel",
                    if (emphasized) ButtonStyle.Filled else ButtonStyle.Outlined,
                    enabled,
                ) { cancel(completion.id) },
                dismiss = Action("그만두기", "dismiss-care-cancel", enabled = enabled) { ask(null, null) },
            )
        } else {
            ActionButton("최근 $label 완료 취소", "cancel-care-${type.stored}", enabled = enabled) { ask(null, completion.id) }
        }
    }
    message?.let { AppText(it, Modifier.testTag("care-message"), TextRole.Error) }
}
