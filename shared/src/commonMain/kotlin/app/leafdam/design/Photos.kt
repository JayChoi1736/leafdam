package app.leafdam.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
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

/** The px a photo is read at: across the screen, and in a list where many are in memory at once. */
internal const val PHOTO_SIDE = 1024
private const val TILE_SIDE = 512

private class LoadedPhoto(val photoId: String, val bitmap: ImageBitmap?)

/** Photo [photoId] once it is read; its bitmap is null while the file is not here or cannot be opened. */
@Composable
private fun loadedPhoto(photos: GrowthPhotos, photoId: String, reloadKey: Int, maxSide: Int): LoadedPhoto? =
    produceState<LoadedPhoto?>(null, photoId, reloadKey) {
        val last = value
        if (last?.photoId == photoId && last.bitmap != null) return@produceState
        value = try {
            LoadedPhoto(photoId, photos.load(photoId, maxSide))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadedPhoto(photoId, null)
        }
    }.value?.takeIf { it.photoId == photoId }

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
    val bitmap = photoId?.let { loadedPhoto(photos, it, reloadKey, maxSide) }?.bitmap
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.primaryContainer), Alignment.Center) {
        if (bitmap == null) {
            Artwork(PLANT_DRAWINGS[(plantId % PLANT_DRAWINGS.size).toInt()], Modifier.matchParentSize())
        } else {
            Image(bitmap, contentDescription = null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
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
    val loaded = loadedPhoto(photos, photoId, reloadKey, PHOTO_SIDE)
    val bitmap = loaded?.bitmap
    when {
        loaded == null -> Box(frame.background(MaterialTheme.colorScheme.surfaceContainerHighest))
        bitmap == null -> AppText(missingMessage, Modifier.tagged("$tag-missing"), missingRole)
        else -> Image(bitmap, description, frame.tagged(tag), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun PhotoSheet(onGallery: () -> Unit, onDismiss: () -> Unit) {
    BottomSheet("사진 가져오기", "photo-sheet", onDismiss, "이 기기에 있는 사진 한 장을 골라 주세요.") { close ->
        MenuRow(Res.drawable.leafdam_ic_photo, "갤러리에서 고르기", "photo-gallery", supporting = "Android 사진 선택기") { close(onGallery) }
    }
}
