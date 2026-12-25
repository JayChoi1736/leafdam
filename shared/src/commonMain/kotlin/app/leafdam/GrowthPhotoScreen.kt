package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncStatuses
import app.leafdam.design.ActionButton
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.ButtonStyle
import app.leafdam.design.FULL_SIDE
import app.leafdam.design.LeafdamTheme
import app.leafdam.design.LightBarIcons
import app.leafdam.design.PhotoImage
import app.leafdam.design.PhotoState
import app.leafdam.design.ScreenFrame
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.photoState
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_edit
import app.leafdam.resources.leafdam_ic_photo
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_NOT_FETCHED
import app.leafdam.ui.dayLabel

private const val CLOSE_UP = 2.5f
private const val CLOSEST = 5f

private class PhotosData(val plant: Plant?, val records: List<GrowthRecord>)

/** The photo of growth record [recordId] across the screen, with the plant's other photos to its sides, newest first. */
@Composable
internal fun GrowthPhotoScreen(
    plantId: Long,
    recordId: String,
    plants: PlantRepository,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
    sync: SyncStatuses,
) {
    // Kept by record, not by place: a day changed in the form moves the photo among the others.
    var shownId by rememberSaveable { mutableStateOf(recordId) }
    var wasShown by rememberSaveable { mutableStateOf(false) }
    val data = produceState<PhotosData?>(null, refreshKey) {
        value = PhotosData(plants.get(plantId), growth.recordsFor(plantId).filter { it.photo != null })
    }.value
    val plant = data?.plant
    if (data == null || plant == null || data.records.none { it.id == shownId }) {
        // Taken out of its record in the form opened from here: there is nothing to come back to.
        if (data != null && wasShown) LaunchedEffect(Unit) { navigator.back() }
        ScreenScaffold("성장 사진", onBack = navigator::back, loading = data == null || wasShown) { Gone(PHOTO_GONE, navigator) }
        return
    }
    val records by rememberUpdatedState(data.records)
    val pager = remember { PagerState(data.records.indexOfFirst { it.id == shownId }) { records.size } }
    val record = data.records[pager.currentPage.coerceAtMost(data.records.lastIndex)]
    LaunchedEffect(record.id) {
        shownId = record.id
        wasShown = true
    }
    var zoomed by remember { mutableStateOf(false) }

    // Dark all around the photo in both themes, so that nothing outshines it.
    LightBarIcons(refreshKey)
    LeafdamTheme(dark = true) {
        ScreenFrame(
            dayLabel(record.epochDay, today.epochDay),
            onBack = navigator::back,
            actions = {
                if (data.records.size > 1) {
                    AppText("${pager.currentPage + 1} / ${data.records.size}", Modifier.padding(end = Spacing.lg).tagged("photo-place"), TextRole.Supporting)
                }
            },
            bottomBar = { Caption(plant, record) { navigator.open(Screen.EditGrowth(plantId, record.id)) } },
        ) {
            HorizontalPager(pager, Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim), userScrollEnabled = !zoomed, key = { data.records[it].id }) { page ->
                val shown = data.records[page]
                val photo = checkNotNull(shown.photo)
                val isCurrent = page == pager.currentPage
                ZoomablePhoto(photos, photo, photoDescription(plant, shown, today), refreshKey, sync.photoOnServer(photo.id), isCurrent) { if (isCurrent) zoomed = it }
            }
        }
    }
}

/** One page: pinch or double tap for a closer look. A page swiped away goes back to its whole photo. */
@Composable
private fun ZoomablePhoto(photos: GrowthPhotos, photo: GrowthPhoto, description: String, refreshKey: Int, onServer: Boolean, isCurrent: Boolean, onZoomed: (Boolean) -> Unit) {
    val state = photoState(photos, photo.id, refreshKey, FULL_SIDE)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    /** What is under [around] stays there while the photo grows or shrinks, then [move]s; no edge leaves the screen's. */
    fun zoom(to: Float, around: Offset, move: Offset = Offset.Zero) {
        val next = to.coerceIn(1f, CLOSEST)
        val fromCenter = around - Offset(size.width / 2f, size.height / 2f)
        val reach = Offset(size.width * (next - 1) / 2, size.height * (next - 1) / 2)
        val moved = fromCenter - (fromCenter - offset) * (next / scale) + move
        offset = Offset(moved.x.coerceIn(-reach.x, reach.x), moved.y.coerceIn(-reach.y, reach.y))
        scale = next
        onZoomed(next > 1f)
    }
    LaunchedEffect(isCurrent) { if (isCurrent) onZoomed(scale > 1f) else zoom(1f, Offset.Zero) }
    val gestures = rememberTransformableState { centroid, change, pan, _ -> zoom(scale * change, centroid, pan) }
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }, Alignment.Center) {
        when (state) {
            PhotoState.Loading -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            PhotoState.Missing -> Column(Modifier.padding(Spacing.xl), Arrangement.spacedBy(Spacing.md), Alignment.CenterHorizontally) {
                AppIcon(Res.drawable.leafdam_ic_photo, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 48.dp)
                AppText(
                    if (onServer) MESSAGE_PHOTO_NOT_FETCHED else MESSAGE_PHOTO_MISSING, Modifier.tagged("full-photo-missing"),
                    color = MaterialTheme.colorScheme.onSurface, align = TextAlign.Center,
                )
            }
            is PhotoState.Shown -> PhotoImage(
                state,
                description,
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoom(if (scale > 1f) 1f else CLOSE_UP, it) }) }
                    .transformable(gestures, canPan = { scale > 1f })
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
                    .tagged("full-photo"),
            )
        }
    }
}

/** What was written with the photo, under it and not on it. A long memo scrolls. */
@Composable
private fun Caption(plant: Plant, record: GrowthRecord, onEdit: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.md), Arrangement.spacedBy(Spacing.xs)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
            AppText(plant.name, Modifier.weight(1f), TextRole.Title)
            ActionButton("기록 편집", "edit-growth", style = ButtonStyle.Outlined, icon = Res.drawable.leafdam_ic_edit, onClick = onEdit)
        }
        if (record.memo.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState())) { AppText(record.memo, Modifier.tagged("full-photo-memo")) }
        }
    }
}

private const val PHOTO_GONE = "사진을 찾을 수 없어요"
