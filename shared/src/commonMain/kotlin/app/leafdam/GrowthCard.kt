package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRecord
import app.leafdam.data.Plant
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.UnsentChanges
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.LocalSupportingColor
import app.leafdam.design.PHOTO_SIDE
import app.leafdam.design.PhotoImage
import app.leafdam.design.PhotoState
import app.leafdam.design.Spacing
import app.leafdam.design.TILE_SIDE
import app.leafdam.design.TextRole
import app.leafdam.design.photoState
import app.leafdam.design.spokenAs
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_check
import app.leafdam.resources.leafdam_ic_edit
import app.leafdam.resources.leafdam_ic_photo
import app.leafdam.ui.MARK_CHANGED
import app.leafdam.ui.MARK_PHOTO_UPLOADED
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.MESSAGE_PHOTO_NOT_FETCHED
import app.leafdam.ui.dateText
import app.leafdam.ui.dayLabel
import app.leafdam.ui.growthSummary
import app.leafdam.ui.photoRetryable
import app.leafdam.ui.photoSyncLabel
import kotlinx.coroutines.launch

/** What every growth card of one plant needs besides its record. */
internal class GrowthCards(
    val plant: Plant,
    val photos: GrowthPhotos,
    val refreshKey: Int,
    val today: Today,
    val sync: SyncStatuses,
    val unsent: UnsentChanges,
    val navigator: ScreenNavigator,
)

internal fun photoDescription(plant: Plant, record: GrowthRecord, today: Today) = "${dateText(record.epochDay, today.epochDay)} ${plant.name} 성장 사진"

/**
 * One growth record. A tap changes it; a tap on its photo shows the photo full screen. The photo is
 * [large] on the history page and beside the memo elsewhere. The photo's way to the server is shown
 * apart from the record's (P-1, P-4).
 */
@Composable
internal fun GrowthCard(cards: GrowthCards, record: GrowthRecord, index: Int, large: Boolean, modifier: Modifier = Modifier) = with(cards) {
    val photo = record.photo
    val state = photo?.let { photoState(photos, it.id, refreshKey, if (large) PHOTO_SIDE else TILE_SIDE) }
    val upload = photo?.let { sync.photo(it.id) }
    val onServer = photo != null && sync.photoOnServer(photo.id)
    AppCard(modifier, "growth-$index", { navigator.open(Screen.EditGrowth(plant.id, record.id)) }, "성장 기록 바꾸기") {
        if (state != null && large) PhotoButton(record, state, index, Modifier.fillMaxWidth().aspectRatio(4f / 3f))
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md)) {
            if (state != null && !large) PhotoButton(record, state, index, Modifier.size(96.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.xs)) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).spokenAs(growthSummary(record, today)), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
                        AppText(dayLabel(record.epochDay, today.epochDay), Modifier.weight(1f, fill = false), TextRole.Strong)
                        if (record.updatedAtEpochMillis != null) Badge(MARK_CHANGED)
                    }
                    AppIcon(Res.drawable.leafdam_ic_edit, tint = LocalSupportingColor.current, size = 20.dp)
                }
                if (record.memo.isNotEmpty()) AppText(record.memo)
                if (state == PhotoState.Missing) {
                    StatusLine(if (onServer) MESSAGE_PHOTO_NOT_FETCHED else MESSAGE_PHOTO_MISSING, "growth-photo-$index-missing", failed = !onServer)
                }
            }
        }
        if (upload != null) StatusLine(photoSyncLabel(upload), "photo-sync-$index", failed = upload.state != SyncState.WAITING)
        if (onServer && state != PhotoState.Missing) UploadedLine("photo-uploaded-$index")
        SyncLine(sync.growthRecord(record.id), "sync-growth-$index")
        if (photo != null && upload != null && photoRetryable(upload)) RetryPhoto(photo.id, "retry-photo-$index")
    }
}

@Composable
private fun GrowthCards.PhotoButton(record: GrowthRecord, state: PhotoState, index: Int, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val isShown = state is PhotoState.Shown
    val opens = Modifier.clickable(onClickLabel = "사진 크게 보기", role = Role.Button) { navigator.open(Screen.GrowthPhoto(plant.id, record.id)) }
        .tagged("growth-photo-$index")
    Box(
        modifier.clip(MaterialTheme.shapes.medium).background(if (isShown) colors.primaryContainer else colors.surfaceContainerHighest)
            .then(if (isShown) opens else Modifier),
        Alignment.Center,
    ) {
        PhotoImage(state, photoDescription(plant, record, today), Modifier.matchParentSize())
        if (state == PhotoState.Missing) AppIcon(Res.drawable.leafdam_ic_photo, tint = colors.onSurfaceVariant, size = 32.dp)
    }
}

@Composable
private fun UploadedLine(tag: String) = Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
    AppIcon(Res.drawable.leafdam_ic_check, tint = MaterialTheme.colorScheme.primary, size = 18.dp)
    AppText(MARK_PHOTO_UPLOADED, Modifier.tagged(tag), TextRole.Supporting)
}

/** Another try for one photo. Its state changes to waiting at once, which takes the button away. */
@Composable
private fun GrowthCards.RetryPhoto(photoId: String, tag: String) {
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf(false) }
    ActionButton("사진 다시 올리기", tag, Modifier.fillMaxWidth(), ButtonStyle.Outlined, busy = asked) {
        asked = true
        scope.launch {
            try {
                unsent.retryPhoto(photoId)
            } finally {
                asked = false
            }
        }
    }
}
