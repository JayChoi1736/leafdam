package app.leafdam.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import app.leafdam.data.GrowthPhotos
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_photo
import app.leafdam.resources.leafdam_plant_aloe
import app.leafdam.resources.leafdam_plant_calathea
import app.leafdam.resources.leafdam_plant_monstera
import app.leafdam.resources.leafdam_plant_pothos
import app.leafdam.resources.leafdam_plant_rubber_plant
import app.leafdam.resources.leafdam_plant_snake_plant
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import kotlin.coroutines.cancellation.CancellationException

private val PLANT_DRAWINGS = listOf(
    Res.drawable.leafdam_plant_monstera,
    Res.drawable.leafdam_plant_snake_plant,
    Res.drawable.leafdam_plant_rubber_plant,
    Res.drawable.leafdam_plant_pothos,
    Res.drawable.leafdam_plant_calathea,
    Res.drawable.leafdam_plant_aloe,
)

/** The px a photo is read at: the whole screen, across a card, and in a list where many are in memory at once. */
internal const val FULL_SIDE = 1536
internal const val PHOTO_SIDE = 1024
internal const val TILE_SIDE = 512

/** A photo on its way to the screen. [Missing]: its file is not here or cannot be opened; the record stays. */
internal sealed interface PhotoState {
    data object Loading : PhotoState
    data object Missing : PhotoState
    class Shown(val bitmap: ImageBitmap) : PhotoState
}

/** Photo [photoId], read off the main thread; a photo shown a moment ago is there at once. */
@Composable
internal fun photoState(photos: GrowthPhotos, photoId: String, reloadKey: Int, maxSide: Int): PhotoState = key(photoId) {
    produceState(remember { photos.recent(photoId, maxSide)?.let(PhotoState::Shown) ?: PhotoState.Loading }, reloadKey) {
        if (value is PhotoState.Shown) return@produceState
        value = try {
            photos.load(photoId, maxSide)?.let(PhotoState::Shown) ?: PhotoState.Missing
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhotoState.Missing
        }
    }.value
}

/** [state]'s photo, whole and centered whatever its shape, fading in over the waiting color. */
@Composable
internal fun PhotoImage(state: PhotoState, description: String?, modifier: Modifier = Modifier) {
    val opacity by animateFloatAsState(if (state is PhotoState.Shown) 1f else 0f, tween(Motion.CONTENT))
    if (state is PhotoState.Shown) Image(state.bitmap, description, modifier.graphicsLayer { alpha = opacity }, contentScale = ContentScale.Fit)
}

/**
 * The picture of a plant: its newest growth photo [photoId], or a drawing that stays the same for
 * this plant. Only a picture next to the plant's name, so screen readers skip it.
 */
@Composable
internal fun PlantPicture(
    plantId: Long,
    photoId: String?,
    photos: GrowthPhotos,
    reloadKey: Int,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.medium,
    maxSide: Int = TILE_SIDE,
) {
    val state = photoId?.let { photoState(photos, it, reloadKey, maxSide) } ?: PhotoState.Missing
    val colors = MaterialTheme.colorScheme
    val paper = if (state == PhotoState.Loading) colors.surfaceContainerHighest else colors.primaryContainer
    Box(modifier.clip(shape).background(paper), Alignment.Center) {
        if (state == PhotoState.Missing) {
            Artwork(PLANT_DRAWINGS[(plantId % PLANT_DRAWINGS.size).toInt()], Modifier.matchParentSize())
        } else {
            PhotoImage(state, description = null, Modifier.matchParentSize())
        }
    }
}

/**
 * Photo [photoId], or [missingMessage] while its file cannot be opened; the record stays either
 * way. Read again when [reloadKey] changes, e.g. after the file came from the server.
 */
@Composable
internal fun PhotoView(
    photos: GrowthPhotos,
    photoId: String,
    description: String,
    tag: String,
    reloadKey: Int = 0,
    missingMessage: String = MESSAGE_PHOTO_MISSING,
    missingRole: TextRole = TextRole.Error,
) {
    val frame = Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(MaterialTheme.shapes.medium)
    when (val state = photoState(photos, photoId, reloadKey, PHOTO_SIDE)) {
        PhotoState.Loading -> Box(frame.background(MaterialTheme.colorScheme.surfaceContainerHighest))
        PhotoState.Missing -> AppText(missingMessage, Modifier.tagged("$tag-missing"), missingRole)
        is PhotoState.Shown -> Image(state.bitmap, description, frame.tagged(tag), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun PhotoSheet(onGallery: () -> Unit, onDismiss: () -> Unit) {
    BottomSheet("사진 가져오기", "photo-sheet", onDismiss, "이 기기에 있는 사진 한 장을 골라 주세요.") { close ->
        MenuRow(Res.drawable.leafdam_ic_photo, "갤러리에서 고르기", "photo-gallery", supporting = "Android 사진 선택기") { close(onGallery) }
    }
}
