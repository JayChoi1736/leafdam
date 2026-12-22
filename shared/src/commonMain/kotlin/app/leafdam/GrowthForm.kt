package app.leafdam

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.PhotoPick
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.ui.MESSAGE_PHOTO_LOST
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.parseGrowthInput
import app.leafdam.ui.pickMessage
import kotlin.coroutines.cancellation.CancellationException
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
    navigator: Navigator,
) {
    val data = produceState<GrowthFormData?>(null, plantId, recordId) {
        value = GrowthFormData(clock.todayEpochDay(), plants.get(plantId), recordId?.let { growth.get(plantId, it) })
    }.value ?: return
    val saved = data.record
    if (data.plant == null || (recordId != null && saved == null)) {
        ScreenColumn {
            Title("성장 기록을 찾을 수 없어요")
            ActionButton("돌아가기", "dismiss") { navigator.back() }
        }
        return
    }
    val id by rememberSaveable { mutableStateOf(recordId ?: newId("g", clock)) }
    var date by rememberSaveable { mutableStateOf(formatEpochDay(saved?.epochDay ?: data.today)) }
    var memo by rememberSaveable { mutableStateOf(saved?.memo ?: "") }
    var photoValue by rememberSaveable { mutableStateOf(encodePhoto(saved?.photo)) }
    val photo = decodePhoto(photoValue)
    var dateError by rememberSaveable { mutableStateOf<String?>(null) }
    var memoError by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    /** Deletes the staged copy of [old] unless it is the photo the saved record already has. */
    suspend fun discardIfUnsaved(old: GrowthPhoto?) {
        if (old != null && old.id != saved?.photo?.id) photos.discardStaged(old.id)
    }

    val pick = photos.rememberPicker { uri ->
        if (uri == null) return@rememberPicker // canceled: nothing changes
        busy = true
        scope.launch {
            val result = photos.stage(uri, newId("p", clock), clock.nowMillis())
            message = pickMessage(result)
            if (result is PhotoPick.Staged) {
                discardIfUnsaved(decodePhoto(photoValue))
                photoValue = encodePhoto(result.photo)
                memoError = null
            }
            busy = false
        }
    }

    ScreenColumn {
        Title(if (saved == null) "성장 기록 쓰기" else "성장 기록 수정")
        BasicText(data.plant.name, Modifier.testTag("growth-plant"), style = BodyStyle)
        LabeledField("날짜 (연-월-일)", date, "growth-date", dateError) {
            date = it
            dateError = null
        }
        LabeledField("메모", memo, "growth-memo", memoError, singleLine = false) {
            memo = it
            memoError = null
        }
        Section("사진")
        if (photo == null) {
            BasicText("사진 없음", Modifier.testTag("growth-no-photo"), style = SecondaryStyle)
        } else {
            PhotoView(photos, photo.id, "고른 사진", "growth-form-photo")
        }
        message?.let { BasicText(it, Modifier.testTag("growth-message"), style = ErrorStyle) }
        ActionButton(if (photo == null) "사진 고르기" else "사진 바꾸기", "pick-photo", enabled = !busy) {
            if (busy) return@ActionButton
            message = null
            pick()
        }
        if (photo != null) {
            ActionButton("사진 빼기", "remove-photo", enabled = !busy) {
                if (busy) return@ActionButton
                photoValue = ""
                message = null
                scope.launch { discardIfUnsaved(photo) }
            }
        }
        ActionButton("저장", "save", enabled = !busy, primary = true) {
            if (busy) return@ActionButton // a second tap before recomposition must not save twice
            val result = parseGrowthInput(date, memo, hasPhoto = photo != null, todayEpochDay = clock.todayEpochDay())
            dateError = result.dateError
            memoError = result.memoError
            val input = result.input ?: return@ActionButton
            busy = true
            scope.launch {
                try {
                    if (photo != null && !photos.keep(photo.id)) {
                        message = MESSAGE_PHOTO_LOST
                    } else {
                        when (val stored = growth.save(id, plantId, input.epochDay, input.memo, photo, clock.nowMillis())) {
                            is GrowthSaveResult.Saved -> {
                                stored.droppedPhotoId?.let { photos.delete(it) }
                                navigator.back()
                            }
                            GrowthSaveResult.OtherPlant -> message = MESSAGE_SAVE_FAILED
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = MESSAGE_SAVE_FAILED
                }
                busy = false
            }
        }
        ActionButton("취소", "cancel", enabled = !busy) {
            if (busy) return@ActionButton
            busy = true
            scope.launch {
                discardIfUnsaved(photo)
                navigator.back()
            }
        }
    }
}

/** Device-made id: [prefix], the instant and a random part. Letters, digits and '-' only, since photo ids name files. */
private fun newId(prefix: String, clock: AppClock): String =
    "$prefix-${clock.nowMillis()}-${Random.nextLong().toULong().toString(16)}"
