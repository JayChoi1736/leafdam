package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncStatuses
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Badge
import app.leafdam.design.ButtonStyle
import app.leafdam.design.Dimens
import app.leafdam.design.EmptyState
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_add
import app.leafdam.ui.deletedPlantNotice
import app.leafdam.ui.nextDueText

private data class PlantsData(
    val plants: List<Plant>,
    val nextDue: Map<Long, Long>,
    val covers: Map<Long, String>,
)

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

    ScreenScaffold("내 식물", loading = data == null) {
        if (data == null) return@ScreenScaffold
        heldDeletes.forEach { held ->
            AppCard(tag = "held-delete-${held.plantId}", onClick = { navigator.open(Screen.Conflicts(held.plantId)) }, clickLabel = "확인하기") {
                Badge("삭제 보류", problem = true)
                AppText(deletedPlantNotice(held))
            }
        }
        if (data.plants.isEmpty()) {
            EmptyState("아직 식물이 없어요.", "첫 식물을 추가해 보세요.", "plants-empty") {
                ActionButton("식물 추가", "add-plant", it, ButtonStyle.Filled, Res.drawable.leafdam_ic_add) { navigator.open(Screen.AddPlant) }
            }
            return@ScreenScaffold
        }
        SectionHead("식물 ${data.plants.size}개") {
            ActionButton("식물 추가", "add-plant", style = ButtonStyle.Filled, icon = Res.drawable.leafdam_ic_add) { navigator.open(Screen.AddPlant) }
        }
        val columns = if (LocalDensity.current.fontScale >= Dimens.LARGE_FONT_SCALE) 1 else 2
        data.plants.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), Arrangement.spacedBy(Spacing.md)) {
                row.forEach { plant ->
                    AppCard(
                        Modifier.weight(1f).fillMaxHeight(),
                        "plant-item-${plant.id}",
                        onClick = { navigator.open(Screen.PlantDetail(plant.id)) },
                        clickLabel = "상세 보기",
                        padding = PaddingValues(),
                    ) {
                        PlantPicture(plant.id, data.covers[plant.id], photos, refreshKey, Modifier.fillMaxWidth().height(112.dp), RectangleShape)
                        Column(Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.md), Arrangement.spacedBy(Spacing.xs)) {
                            AppText(plant.name, role = TextRole.Title)
                            plant.location?.let { AppText(it, role = TextRole.Supporting) }
                            val due = data.nextDue[plant.id]
                            AppText(if (due == null) "물주기 일정 없음" else nextDueText("물주기", due, today.epochDay), role = TextRole.Supporting)
                            SyncLine(sync.anyOfPlant(plant.id), "sync-plant-${plant.id}")
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
