package app.leafdam

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.PhotoPick
import app.leafdam.design.ActionButton
import app.leafdam.design.ButtonGroup
import app.leafdam.design.ButtonStyle
import app.leafdam.design.PhotoSheet
import app.leafdam.design.PhotoView
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_photo
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The photo as one saveable string, so a pick survives rotation and process death. */
private fun encodePhoto(photo: GrowthPhoto?): String =
    photo?.let { listOf(it.id, it.sourceUri, it.mimeType ?: "", it.byteSize, it.addedAtEpochMillis).joinToString("\n") } ?: ""

private fun decodePhoto(value: String): GrowthPhoto? {
    val parts = value.split('\n')
    if (parts.size != 5) return null
    return GrowthPhoto(parts[0], parts[1], parts[2].ifEmpty { null }, parts[3].toLong(), parts[4].toLong())
}

/**
 * The one photo of a growth record while its form is open; [savedId] is the one the record already
 * has. Picking copies the photo at once (GrowthPhotos.stage). A canceled or failed pick leaves the
 * current one as it was, and [message] says why.
 */
@Stable
internal class PhotoDraft(
    private val savedId: String?,
    private val photos: GrowthPhotos,
    private val clock: AppClock,
    private val scope: CoroutineScope,
    private val problemWith: (PhotoPick) -> String?,
    value: MutableState<String>,
    message: MutableState<Answer?>,
) {
    private var value by value
    var message by message
    var copying by mutableStateOf(false)
        private set
    var openPicker: () -> Unit = {}

    val photo: GrowthPhoto? get() = decodePhoto(value)
    val changed: Boolean get() = copying || photo?.id != savedId

    fun take(uri: String?) {
        if (uri == null) return // canceled: nothing changes
        copying = true
        scope.launch {
            val result = photos.stage(uri, newId("p", clock), clock.nowMillis())
            message = problemWith(result)?.let(::Answer)
            if (result is PhotoPick.Staged) replace(result.photo)
            copying = false
        }
    }

    fun remove() {
        message = null
        replace(null)
    }

    private fun replace(new: GrowthPhoto?) {
        val old = photo
        value = encodePhoto(new)
        scope.launch { discard(old) }
    }

    /** Deletes the staged copy of [old] unless it is the photo the saved record already has. */
    suspend fun discard(old: GrowthPhoto? = photo) {
        if (old != null && old.id != savedId) photos.discardStaged(old.id)
    }
}

/**
 * Belongs to the form, not to a part of it that may leave: the system's picker answers to it.
 * [problemWith] says why a pick attached nothing, and what the user can do on this form instead.
 */
@Composable
internal fun rememberPhotoDraft(
    saved: GrowthPhoto?,
    photos: GrowthPhotos,
    clock: AppClock,
    problemWith: (PhotoPick) -> String?,
): PhotoDraft {
    val value = rememberSaveable { mutableStateOf(encodePhoto(saved)) }
    val message = rememberSaveable(stateSaver = Answer.Saver) { mutableStateOf(null) }
    val scope = rememberCoroutineScope()
    val draft = remember { PhotoDraft(saved?.id, photos, clock, scope, problemWith, value, message) }
    val pick = photos.rememberPicker(draft::take)
    SideEffect { draft.openPicker = pick }
    return draft
}

/** The photo of [draft], or [empty], with the buttons that choose, change and remove it. */
@Composable
internal fun PhotoSlot(draft: PhotoDraft, photos: GrowthPhotos, enabled: Boolean, onRemove: () -> Unit, empty: @Composable () -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val photo = draft.photo
    val focus = LocalFocusManager.current
    // A field in use brings its keyboard back after the picker, and the page would go with it, away from this answer.
    LaunchedEffect(draft.message) { if (draft.message?.isNew == true) focus.clearFocus() }
    if (photo == null) empty() else PhotoView(photos, photo.id, "고른 사진", "form-photo")
    draft.message?.let { AnswerLine(it, "photo-message") }
    ButtonGroup {
        ActionButton(
            if (draft.copying) "가져오는 중" else if (photo == null) "사진 고르기" else "사진 바꾸기",
            "pick-photo",
            style = ButtonStyle.Outlined,
            icon = Res.drawable.leafdam_ic_photo,
            enabled = enabled,
            busy = draft.copying,
        ) {
            draft.message = null
            choosing = true
        }
        if (photo != null) ActionButton("사진 빼기", "remove-photo", enabled = enabled && !draft.copying, onClick = onRemove)
    }
    if (choosing) PhotoSheet(onGallery = { draft.openPicker() }, onDismiss = { choosing = false })
}

/** Device-made id: [prefix], the instant and a random part. Letters, digits and '-' only, since photo ids name files. */
internal fun newId(prefix: String, clock: AppClock): String =
    "$prefix-${clock.nowMillis()}-${Random.nextLong().toULong().toString(16)}"
