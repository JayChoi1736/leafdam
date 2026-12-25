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
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.CalendarSheet
import app.leafdam.design.ConfirmDialog
import app.leafdam.design.DateField
import app.leafdam.design.DialogAction
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.LocalSnackbars
import app.leafdam.design.MainActionBar
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.TextRole
import app.leafdam.design.leaveGuard
import app.leafdam.design.tagged
import app.leafdam.ui.ERROR_GROWTH_EMPTY
import app.leafdam.ui.MESSAGE_PHOTO_LOST
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.checkGrowth
import app.leafdam.ui.growthDays
import app.leafdam.ui.growthQuickDays
import app.leafdam.ui.memoCount
import app.leafdam.ui.memoProblem
import app.leafdam.ui.pastDayLabel
import app.leafdam.ui.pickMessage
import kotlinx.coroutines.launch

private const val TITLE = "성장 기록"

private data class GrowthFormData(val today: Long, val plant: Plant?, val record: GrowthRecord?)

/**
 * Write or edit a growth record: date (today by default), at most one photo ([PhotoDraft]) and a
 * memo. It opens without the keyboard, which would push the date and the photo out of sight. Saving
 * keeps the picked copy, stores record and photo metadata in one transaction, then deletes the photo
 * the record dropped.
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
    val plant = data?.plant
    when {
        data == null -> ScreenScaffold(TITLE, onBack = navigator::back, loading = true) {}
        plant == null || (recordId != null && data.record == null) -> ScreenScaffold(TITLE, onBack = navigator::back) {
            Gone("성장 기록을 찾을 수 없어요", navigator)
        }
        else -> LoadedGrowthForm(plant, data.record, data.today, growth, photos, clock, today, navigator)
    }
}

@Composable
private fun LoadedGrowthForm(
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
    val draft = rememberPhotoDraft(saved?.photo, photos, clock, ::pickMessage)
    var dateError by rememberSaveable { mutableStateOf<String?>(null) }
    var memoError by rememberSaveable { mutableStateOf<String?>(null) }
    var saveError by rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    var pickingDay by rememberSaveable { mutableStateOf(false) }
    var askRemovePhoto by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val busy = draft.copying || saving
    val memoFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbars = LocalSnackbars.current

    val changed = day != firstDay || memo != (saved?.memo ?: "") || draft.changed
    val leave = leaveGuard(changed, saving) {
        scope.launch {
            draft.discard()
            navigator.back()
        }
    }

    fun save() {
        if (draft.copying || saving) return // a second tap before recomposition must not save twice
        saveError = null
        draft.message = null
        val photo = draft.photo
        val result = checkGrowth(day, memo, hasPhoto = photo != null, todayEpochDay = clock.todayEpochDay())
        dateError = result.dateError
        memoError = result.memoError
        if (memoError != null) memoFocus.requestFocus()
        val input = result.input ?: return
        saving = true
        scope.launch {
            val answer = messageOf {
                if (photo != null && !photos.keep(photo.id)) return@messageOf MESSAGE_PHOTO_LOST
                when (val stored = growth.save(id, plant.id, input.epochDay, input.memo, photo, clock.nowMillis())) {
                    is GrowthSaveResult.Saved -> {
                        stored.droppedPhotoId?.let { photos.delete(it) }
                        null
                    }
                    GrowthSaveResult.OtherPlant -> MESSAGE_SAVE_FAILED
                }
            }
            if (answer == null) {
                snackbars.show("성장 기록을 저장했어요.")
                navigator.back()
            } else {
                if (answer.text == MESSAGE_PHOTO_LOST) draft.message = answer else saveError = answer
                saving = false
            }
        }
    }

    ScreenScaffold(
        TITLE,
        onBack = leave,
        bottomBar = {
            MainActionBar {
                ActionButton(if (saving) "저장 중" else "기록 저장", "save", it, ButtonStyle.Filled, enabled = !draft.copying, busy = saving) { save() }
            }
        },
    ) {
        val title = if (saved == null) "오늘의 변화를 남겨요" else "성장 기록을 고쳐요"
        Lead(title, "${plant.name} · ${if (saved == null) "새 기록" else "기록 수정"}", supportingTag = "growth-plant")
        AppCard {
            AppText("기록 날짜", role = TextRole.Title)
            DateField("성장 기록 날짜", day, pastDayLabel(day, today.epochDay), today.epochDay, "growth-date", dateError, enabled = !busy) {
                pickingDay = true
            }
        }
        AppCard {
            AppText("사진", role = TextRole.Title)
            PhotoSlot(draft, photos, enabled = !busy, onRemove = { askRemovePhoto = true }) {
                AppText("사진이나 메모 한 가지만 있어도 좋아요.", Modifier.tagged("growth-no-photo"), TextRole.Supporting)
            }
        }
        AppCard {
            // A photo answers "neither photo nor memo", so that error holds only without one.
            val error = memoError.takeUnless { it == ERROR_GROWTH_EMPTY && draft.photo != null }
            LabeledField(
                "메모", memo, "growth-memo", error, placeholder = "예: 새 잎이 한 장 나왔어요.", counter = memoCount(memo), singleLine = false,
                enabled = !saving, focus = memoFocus,
            ) { typed ->
                memo = typed
                memoError = memoError?.let { memoProblem(typed, hasPhoto = draft.photo != null) }
            }
        }
        saveError?.let { AnswerNotice(it, "save-error") }
    }
    if (pickingDay) {
        CalendarSheet(
            "성장 기록 날짜",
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
    if (askRemovePhoto) {
        ConfirmDialog(
            "성장 기록에서 사진을 뺄까요?",
            "저장하기 전에는 기록이 바뀌지 않아요. 사진을 빼려면 메모가 필요해요.",
            DialogAction("사진 빼기", "confirm-remove-photo") {
                askRemovePhoto = false
                draft.remove()
            },
            DialogAction("사진 유지", "dismiss-remove-photo") { askRemovePhoto = false },
        )
    }
}
