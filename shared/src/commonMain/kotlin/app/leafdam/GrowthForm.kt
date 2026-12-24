package app.leafdam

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
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.PhotoPick
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonGroup
import app.leafdam.design.ButtonStyle
import app.leafdam.design.CalendarSheet
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DateField
import app.leafdam.design.DialogAction
import app.leafdam.design.FocusOnOpen
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.PhotoSheet
import app.leafdam.design.PhotoView
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_photo
import app.leafdam.ui.MESSAGE_PHOTO_LOST
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.checkGrowth
import app.leafdam.ui.growthDays
import app.leafdam.ui.growthQuickDays
import app.leafdam.ui.pastDayLabel
import app.leafdam.ui.pickMessage
import kotlin.random.Random
import kotlinx.coroutines.launch

private data class GrowthFormData(val today: Long, val plant: Plant?, val record: GrowthRecord?)

/** The form's photo as one saveable string, so a pick survives rotation and process death. */
private fun encodePhoto(photo: GrowthPhoto?): String =
    photo?.let { listOf(it.id, it.sourceUri, it.mimeType ?: "", it.byteSize, it.addedAtEpochMillis).joinToString("\n") } ?: ""

private fun decodePhoto(value: String): GrowthPhoto? {
    val parts = value.split('\n')
    if (parts.size != 5) return null
    return GrowthPhoto(parts[0], parts[1], parts[2].ifEmpty { null }, parts[3].toLong(), parts[4].toLong())
}

/**
 * Write or edit a growth record: date (today by default), memo and at most one photo from the
 * system photo picker. Picking copies the photo at once (GrowthPhotos.stage); a canceled or
 * failed pick leaves date, memo and the current photo as they were. Saving keeps the copy,
 * stores record and photo metadata in one transaction, then deletes the photo the record dropped.
 */
@Composable
internal fun GrowthForm(
    plantId: Long,
    recordId: String?,
    plants: PlantRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
) {
    val data = produceState<GrowthFormData?>(null, plantId, recordId) {
        value = GrowthFormData(clock.todayEpochDay(), plants.get(plantId), recordId?.let { growth.get(plantId, it) })
    }.value
    val title = if (recordId == null) "성장 기록 쓰기" else "성장 기록 수정"
    val plant = data?.plant
    when {
        data == null -> ScreenScaffold(title, onBack = navigator::back, loading = true) {}
        plant == null || (recordId != null && data.record == null) -> ScreenScaffold(title, onBack = navigator::back) {
            Gone("성장 기록을 찾을 수 없어요", navigator)
        }
        else -> LoadedGrowthForm(title, plant, data.record, data.today, growth, photos, clock, today, navigator)
    }
}

@Composable
private fun LoadedGrowthForm(
    title: String,
    plant: Plant,
    saved: GrowthRecord?,
    openedOn: Long,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    today: Today,
    navigator: ScreenNavigator,
) {
    val id by rememberSaveable { mutableStateOf(saved?.id ?: newId("g", clock)) }
    val firstDay by rememberSaveable { mutableStateOf(saved?.epochDay ?: openedOn) }
    var day by rememberSaveable { mutableStateOf(firstDay) }
    var memo by rememberSaveable { mutableStateOf(saved?.memo ?: "") }
    var photoValue by rememberSaveable { mutableStateOf(encodePhoto(saved?.photo)) }
    val photo = decodePhoto(photoValue)
    var dateError by rememberSaveable { mutableStateOf<String?>(null) }
    var memoError by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var pickingDay by rememberSaveable { mutableStateOf(false) }
    var choosingPhoto by rememberSaveable { mutableStateOf(false) }
    var askRemovePhoto by rememberSaveable { mutableStateOf(false) }
    var copying by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val busy = copying || saving
    val memoFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    /** Deletes the staged copy of [old] unless it is the photo the saved record already has. */
    suspend fun discardIfUnsaved(old: GrowthPhoto?) {
        if (old != null && old.id != saved?.photo?.id) photos.discardStaged(old.id)
    }

    val pick = photos.rememberPicker { uri ->
        if (uri == null) return@rememberPicker // canceled: nothing changes
        copying = true
        scope.launch {
            val result = photos.stage(uri, newId("p", clock), clock.nowMillis())
            message = pickMessage(result)?.let(::Answer)
            if (result is PhotoPick.Staged) {
                discardIfUnsaved(decodePhoto(photoValue))
                photoValue = encodePhoto(result.photo)
                memoError = null
            }
            copying = false
        }
    }

    val changed = day != firstDay || memo != (saved?.memo ?: "") || photo?.id != saved?.photo?.id
    val leave = leaveGuard(changed || copying, saving) {
        scope.launch {
            discardIfUnsaved(photo)
            navigator.back()
        }
    }

    fun save() {
        if (busy) return // a second tap before recomposition must not save twice
        val result = checkGrowth(day, memo, hasPhoto = photo != null, todayEpochDay = clock.todayEpochDay())
        dateError = result.dateError
        memoError = result.memoError
        if (memoError != null) memoFocus.requestFocus()
        val input = result.input ?: return
        saving = true
        scope.launch {
            message = messageOf {
                if (photo != null && !photos.keep(photo.id)) return@messageOf MESSAGE_PHOTO_LOST
                when (val stored = growth.save(id, plant.id, input.epochDay, input.memo, photo, clock.nowMillis())) {
                    is GrowthSaveResult.Saved -> {
                        stored.droppedPhotoId?.let { photos.delete(it) }
                        null
                    }
                    GrowthSaveResult.OtherPlant -> MESSAGE_SAVE_FAILED
                }
            }
            if (message == null) {
                snackbars.show("성장 기록을 저장했어요.")
                navigator.back()
            } else {
                saving = false
            }
        }
    }

    ScreenScaffold(
        title,
        onBack = leave,
        bottomBar = {
            MainActionBar {
                ActionButton(if (saving) "저장 중" else "기록 저장", "save", it, ButtonStyle.Filled, enabled = !copying, busy = saving) { save() }
            }
        },
    ) {
        Lead(plant.name, titleTag = "growth-plant")
        AppCard {
            AppText("날짜", role = TextRole.Title)
            DateField("성장 기록 날짜", day, pastDayLabel(day, today.epochDay), today.epochDay, "growth-date", dateError, enabled = !busy) {
                pickingDay = true
            }
        }
        AppCard {
            AppText("사진", role = TextRole.Title)
            if (photo == null) {
                AppText("사진 한 장을 함께 남길 수 있어요.", Modifier.tagged("growth-no-photo"), TextRole.Supporting)
            } else {
                PhotoView(photos, photo.id, "고른 사진", "growth-form-photo")
            }
            message?.let { AnswerLine(it, "growth-message") }
            ButtonGroup {
                ActionButton(
                    if (copying) "가져오는 중" else if (photo == null) "사진 고르기" else "사진 바꾸기",
                    "pick-photo",
                    style = ButtonStyle.Outlined,
                    icon = Res.drawable.leafdam_ic_photo,
                    enabled = !busy,
                    busy = copying,
                ) {
                    message = null
                    choosingPhoto = true
                }
                if (photo != null) ActionButton("사진 빼기", "remove-photo", enabled = !busy) { askRemovePhoto = true }
            }
        }
        AppCard {
            LabeledField(
                "메모", memo, "growth-memo", memoError, placeholder = "새 잎, 물 준 양처럼 남기고 싶은 것", singleLine = false,
                enabled = !saving, focus = memoFocus,
            ) {
                memo = it
                memoError = null
            }
        }
    }
    FocusOnOpen(memoFocus)
    if (pickingDay) {
        CalendarSheet(
            "성장 기록 날짜",
            plant.name,
            day,
            growthDays(today.epochDay),
            today.epochDay,
            growthQuickDays(today.epochDay),
            onApply = {
                day = it
                dateError = null
            },
            onDismiss = { pickingDay = false },
        )
    }
    if (choosingPhoto) PhotoSheet(onGallery = pick, onDismiss = { choosingPhoto = false })
    if (askRemovePhoto) {
        ConfirmDialog(
            "성장 기록에서 사진을 뺄까요?",
            "저장하기 전에는 기록이 바뀌지 않아요. 사진을 빼려면 메모가 필요해요.",
            DialogAction("사진 빼기", "confirm-remove-photo") {
                askRemovePhoto = false
                photoValue = ""
                message = null
                scope.launch { discardIfUnsaved(photo) }
            },
            DialogAction("사진 유지", "dismiss-remove-photo") { askRemovePhoto = false },
        )
    }
}

/** Device-made id: [prefix], the instant and a random part. Letters, digits and '-' only, since photo ids name files. */
private fun newId(prefix: String, clock: AppClock): String =
    "$prefix-${clock.nowMillis()}-${Random.nextLong().toULong().toString(16)}"
