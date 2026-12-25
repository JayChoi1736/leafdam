package app.leafdam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppIcon
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.Hairline
import app.leafdam.design.Lead
import app.leafdam.design.ListScaffold
import app.leafdam.design.LocalSupportingColor
import app.leafdam.design.PlaceholderBar
import app.leafdam.design.PlantPicture
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.focusRing
import app.leafdam.design.spokenAs
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_add
import app.leafdam.resources.leafdam_ic_next
import app.leafdam.ui.nextDueText
import app.leafdam.ui.syncBadge
import app.leafdam.ui.wateringBadge

private data class PlantsData(
    val plants: List<Plant>,
    val nextDue: Map<Long, Long>,
    val covers: Map<Long, String>,
)

/** Every plant as a card with its picture and next watering. */
@Composable
internal fun PlantsScreen(
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    growth: GrowthRepository,
    deletes: DeleteConflicts,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    navigator: ScreenNavigator,
    sync: SyncStatuses,
) {
    val data = produceState<PlantsData?>(null, refreshKey) {
        value = PlantsData(plants.getAll(), schedules.getAll().associate { it.plantId to it.nextDueEpochDay }, growth.covers())
    }.value
    // Plants deleted here whose deletion met another device's change: they are gone from the list,
    // so they are reached from here (CF-2). Read again whenever the queue changes.
    val heldDeletes = produceState(emptyList<DeleteConflict>(), refreshKey, sync) { value = deletes.deletedPlants() }.value
    val columns = if (LocalDensity.current.fontScale >= Dimens.LARGE_FONT_SCALE) 1 else 2

    ListScaffold("내 식물", loading = data == null, placeholders = { PlantPlaceholders(columns) }) {
        if (data == null) return@ListScaffold
        item(key = "lead") {
            Lead("함께 자라는 식물", if (data.plants.isEmpty()) "아직 등록한 식물이 없어요." else "${data.plants.size}개를 돌보고 있어요.", supportingTag = "plants-count")
        }
        val held: LazyListScope.() -> Unit = {
            if (heldDeletes.isNotEmpty()) item(key = "held") { HeldDeletes(heldDeletes) { navigator.open(Screen.Conflicts(it.plantId)) } }
        }
        if (data.plants.isEmpty()) {
            item(key = "empty") {
                EmptyState("초록을 들일 차례예요", "이름만 입력해도 시작할 수 있어요.", "plants-empty") {
                    ActionButton("식물 추가", "add-plant", it, ButtonStyle.Filled, Res.drawable.leafdam_ic_add) { navigator.open(Screen.AddPlant) }
                }
            }
            held()
            return@ListScaffold
        }
        item(key = "add") {
            ActionButton("식물 추가", "add-plant", style = ButtonStyle.Filled, icon = Res.drawable.leafdam_ic_add) { navigator.open(Screen.AddPlant) }
        }
        held()
        plantRows(data.plants, columns) { plant, modifier ->
            PlantTile(plant, data.nextDue[plant.id], data.covers[plant.id], photos, refreshKey, today, sync, beside = columns == 1, modifier) {
                navigator.open(Screen.PlantDetail(plant.id))
            }
        }
    }
}

/** [columns] cards to a row, all as high as the highest of their row. */
private fun LazyListScope.plantRows(plants: List<Plant>, columns: Int, card: @Composable (Plant, Modifier) -> Unit) {
    items(plants.chunked(columns), key = { row -> row.first().id }) { row ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), Arrangement.spacedBy(Spacing.md)) {
            row.forEach { card(it, Modifier.weight(1f).fillMaxHeight()) }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** [beside]: a small picture next to the words, for a card as wide as the page; else the picture is above them. */
@Composable
private fun PlantTile(
    plant: Plant,
    nextDue: Long?,
    cover: String?,
    photos: GrowthPhotos,
    refreshKey: Int,
    today: Today,
    sync: SyncStatuses,
    beside: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
) {
    @Composable
    fun Words() {
        AppText(plant.name, role = TextRole.Title, maxLines = 2)
        plant.location?.let { AppText(it, role = TextRole.Supporting, maxLines = 2) }
        sync.anyOfPlant(plant.id)?.let { StatusLine(syncBadge(it), "sync-plant-${plant.id}", failed = it == SyncState.FAILED || it == SyncState.REJECTED) }
    }

    @Composable
    fun Next() = Badge(
        wateringBadge(nextDue, today.epochDay),
        Modifier.padding(top = Spacing.xs)
            .spokenAs(if (nextDue == null) "물주기 일정 없음" else nextDueText("물주기", nextDue, today.epochDay)),
        problem = nextDue != null && nextDue < today.epochDay,
    )

    if (beside) {
        AppCard(modifier, "plant-item-${plant.id}", onOpen, "식물 상세 보기") {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
                PlantPicture(plant.name, cover, photos, refreshKey, Modifier.size(80.dp))
                Column(Modifier.weight(1f), Arrangement.spacedBy(Spacing.xs)) {
                    Words()
                    Next()
                }
            }
        }
    } else {
        AppCard(modifier, "plant-item-${plant.id}", onOpen, "식물 상세 보기", PaddingValues()) {
            PlantPicture(plant.name, cover, photos, refreshKey, Modifier.fillMaxWidth().aspectRatio(4f / 3f), RectangleShape, scale = ContentScale.Fit)
            Column(Modifier.weight(1f).padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.lg), Arrangement.spacedBy(Spacing.xs)) {
                Words()
                Spacer(Modifier.weight(1f)) // the badges of one row stand on one line, with or without a place above them
                Next()
            }
        }
    }
}

/** Plants whose deletion waits for the user, in one card with a line for each. */
@Composable
private fun HeldDeletes(held: List<DeleteConflict>, onOpen: (DeleteConflict) -> Unit) {
    AppCard(padding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md)) {
        AppText("다른 기기에서 바뀌어 아직 지우지 않았어요.", role = TextRole.Supporting)
        Column {
            held.forEachIndexed { index, plant ->
                val interaction = remember { MutableInteractionSource() }
                val shape = MaterialTheme.shapes.small
                if (index > 0) Hairline()
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = Dimens.touchTarget).clip(shape).focusRing(interaction, shape)
                        .clickable(interaction, ripple(), onClickLabel = "삭제 여부 확인", role = Role.Button) { onOpen(plant) }
                        .tagged("held-delete-${plant.plantId}").padding(vertical = Spacing.xs),
                    Arrangement.spacedBy(Spacing.sm),
                    Alignment.CenterVertically,
                ) {
                    AppText(plant.plantName, Modifier.weight(1f), TextRole.Strong, maxLines = 2)
                    Badge("삭제 보류", problem = true)
                    AppIcon(Res.drawable.leafdam_ic_next, tint = LocalSupportingColor.current)
                }
            }
        }
    }
}

@Composable
private fun PlantPlaceholders(columns: Int) {
    PlaceholderBar(0.6f, 34.dp)
    repeat(2) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.md)) {
            repeat(columns) {
                AppCard(Modifier.weight(1f)) {
                    PlaceholderBar(if (columns == 1) 0.3f else 1f, if (columns == 1) 80.dp else 104.dp)
                    PlaceholderBar(0.7f, 18.dp)
                    PlaceholderBar(0.5f, 14.dp)
                }
            }
        }
    }
}
