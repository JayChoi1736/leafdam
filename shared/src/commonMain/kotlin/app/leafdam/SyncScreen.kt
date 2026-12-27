package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.leafdam.auth.AccountState
import app.leafdam.auth.Accounts
import app.leafdam.data.DeleteConflictKind
import app.leafdam.data.DeleteConflicts
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.PlantRepository
import app.leafdam.data.SyncConflicts
import app.leafdam.data.SyncState
import app.leafdam.data.SyncStatuses
import app.leafdam.data.SyncTable
import app.leafdam.data.UnsentChanges
import app.leafdam.design.ActionButton
import app.leafdam.design.AppText
import app.leafdam.design.Artwork
import app.leafdam.design.ButtonStyle
import app.leafdam.design.EmptyState
import app.leafdam.design.Hairline
import app.leafdam.design.HeroCard
import app.leafdam.design.MenuRow
import app.leafdam.design.Notice
import app.leafdam.design.PlantPicture
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.SectionHead
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_offline
import app.leafdam.resources.leafdam_scene_all_done
import app.leafdam.resources.leafdam_scene_problem
import app.leafdam.ui.KEPT_LOCAL
import app.leafdam.ui.MESSAGE_ACCOUNT_OFFLINE
import app.leafdam.ui.RecordKind
import app.leafdam.ui.signInEntry
import app.leafdam.ui.unsentNotice
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.conflate

/**
 * A plant with something only the user can settle: [conflicts] to pick (CF-1 to CF-3), and [stuck]
 * records and photos, of the tables [stuckIn], that the server did not take. [revivable]: the
 * account deleted the plant, and the user may bring it back.
 */
internal data class PlantCheck(
    val plantId: Long,
    val name: String,
    val conflicts: Int,
    val stuck: Int,
    val stuckIn: Set<SyncTable>,
    val revivable: Boolean = false,
) {
    /** Where to pick, or where the reason stands: with the plant and its schedules, else in its history. */
    val opens: Screen
        get() = when {
            conflicts > 0 -> Screen.Conflicts(plantId)
            stuckIn.any { it == SyncTable.PLANTS || it.isSchedule } -> Screen.PlantDetail(plantId)
            stuckIn.all { it == SyncTable.GROWTH_RECORDS || it == SyncTable.PHOTOS } -> Screen.History(plantId, RecordKind.GROWTH)
            else -> Screen.History(plantId)
        }
}

/** What of an account has not reached the server. [unsent] counts what is in [checks] too; null when it could not be read. */
internal data class SyncOverview(val unsent: Int?, val checks: List<PlantCheck>) {
    val conflicts: Int get() = checks.sumOf { it.conflicts }
    val stuck: Int get() = checks.sumOf { it.stuck }

    /** What goes out by itself when there is nothing to pick: [unsent] without [stuck], which nothing sends again. */
    val waiting: Int get() = ((unsent ?: 0) - stuck).coerceAtLeast(0)
}

internal class SyncOverviews(
    private val plants: PlantRepository,
    private val conflicts: SyncConflicts,
    private val deletes: DeleteConflicts,
    private val unsent: UnsentChanges,
) {
    /** For account [userId], whose records are the ones shown now. */
    suspend fun of(userId: String, sync: SyncStatuses): SyncOverview {
        val waiting = plants.getAll().map {
            // A rejected record outranks a conflict in the plant's state, so both may hold one to pick.
            val asks = sync.anyOfPlant(it.id).let { state -> state == SyncState.CONFLICT || state == SyncState.REJECTED }
            val deletions = if (asks) deletes.forPlant(it.id) else emptyList()
            val picks = if (asks) conflicts.forPlant(it.id).size + deletions.size else 0
            val revivable = deletions.any { deletion -> deletion.kind == DeleteConflictKind.CHANGED_DELETED_PLANT }
            PlantCheck(it.id, it.name, picks, sync.stuckOfPlant(it.id), sync.stuckTablesOfPlant(it.id), revivable)
        }
        val deleted = deletes.deletedPlants().map { PlantCheck(it.plantId, it.plantName, conflicts = 1, stuck = 0, stuckIn = emptySet()) }
        return SyncOverview(count(userId), (waiting + deleted).filter { it.conflicts + it.stuck > 0 })
    }

    private suspend fun count(userId: String): Int? = try {
        unsent.count(userId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

/**
 * Read again whenever something is queued, sent or refused; null until the first reading. A reading
 * under way is finished first, as a long upload changes [sync] faster than one takes.
 */
@Composable
internal fun syncOverview(overviews: SyncOverviews, userId: String, sync: SyncStatuses): SyncOverview? {
    val latest by rememberUpdatedState(sync)
    return produceState<SyncOverview?>(null, overviews, userId) {
        value = null
        snapshotFlow { latest }.conflate().collect { value = overviews.of(userId, it) }
    }.value
}

internal const val SYNC_PURPOSE = "다른 기기와 기록을 맞춰요"

/** [overview] in the line of a menu row. */
internal fun syncLine(overview: SyncOverview?): String {
    if (overview?.unsent == null) return SYNC_PURPOSE
    val refused = "보내지 못한 기록 ${overview.stuck}건"
    return when {
        overview.conflicts > 0 -> "확인이 필요한 기록 ${overview.conflicts}건"
        overview.stuck > 0 && overview.waiting > 0 -> "$refused · 보낼 기록 ${overview.waiting}건"
        overview.stuck > 0 -> refused
        overview.waiting > 0 -> "아직 보내지 않은 기록 ${overview.waiting}건"
        else -> "보낼 기록이 없어요"
    }
}

/** The page's headline and the sentence under it. */
internal fun syncSummary(overview: SyncOverview): Pair<String, String> = when {
    overview.unsent == null -> "지금은 확인할 수 없어요" to "기록은 이 기기에 그대로 있어요."
    overview.conflicts > 0 ->
        "확인이 필요한 기록이 ${overview.conflicts}건 있어요" to "다른 기기에서도 바뀐 기록이에요. 남길 내용을 고르면 모든 기기에 반영해요."
    overview.stuck > 0 -> {
        val rest = if (overview.waiting > 0) " 아직 보내지 않은 기록 ${overview.waiting}건은 인터넷에 연결되면 자동으로 보내요." else ""
        "보내지 못한 기록이 ${overview.stuck}건 있어요" to "자동으로 다시 보내지 않아요. 아래에서 식물을 눌러 이유를 확인해 주세요.$rest"
    }
    overview.waiting > 0 -> unsentNotice(overview.waiting) to "이 기기에 저장했어요. 인터넷에 연결되면 자동으로 보내요."
    else -> "보낼 기록이 없어요" to "이 기기의 기록을 모두 보냈어요. 새 기록도 이 기기에 먼저 저장하고 자동으로 보내요."
}

/**
 * What the account has not sent yet and which plants wait for the user. Records go out by themselves
 * when the app is open with a connection (docs/sync-push.md), so nothing here starts that.
 */
@Composable
internal fun SyncScreen(
    accounts: Accounts?,
    overviews: SyncOverviews,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    sync: SyncStatuses,
    refreshKey: Int,
    navigator: ScreenNavigator,
) {
    if (accounts == null) return NoAccounts("동기화", navigator)
    val state by accounts.state.collectAsState()
    when (val current = state) {
        AccountState.Loading -> ScreenScaffold("동기화", navigator::back, loading = true) {}
        is AccountState.SignedIn -> {
            val covers = produceState<Map<Long, String>?>(null, growth, refreshKey) { value = growth.covers() }.value
            SyncPage(syncOverview(overviews, current.userId, sync).takeIf { covers != null }, current.offline, navigator) { plant ->
                PlantPicture(plant.name, covers?.get(plant.plantId), photos, refreshKey, Modifier.size(56.dp))
            }
        }
        is AccountState.ReauthRequired ->
            AccountNeeded("동기화", "로그인이 끊겼어요", "다시 로그인하면 다른 기기와 기록을 이어서 맞춰요. $KEPT_LOCAL", "다시 로그인", navigator)
        AccountState.SignedOut, is AccountState.Deleted ->
            AccountNeeded("동기화", "기록이 이 기기에만 있어요", "로그인하면 다른 기기에서도 같은 기록을 볼 수 있어요.", signInEntry(accounts.config.canJoin), navigator)
    }
}

/** In place of a page that is about an account's records while none is signed in. */
@Composable
internal fun AccountNeeded(bar: String, title: String, text: String, action: String, navigator: ScreenNavigator) = ScreenScaffold(bar, navigator::back) {
    EmptyState(title, text, "account-needed") {
        ActionButton(action, "open-account", it, ButtonStyle.Filled) { navigator.open(Screen.Account) }
    }
}

@Composable
private fun SyncPage(overview: SyncOverview?, offline: Boolean, navigator: ScreenNavigator, picture: @Composable (PlantCheck) -> Unit) =
    ScreenScaffold("동기화", navigator::back, loading = overview == null) {
        if (overview == null) return@ScreenScaffold
        val (title, text) = syncSummary(overview)
        if (offline) Notice(MESSAGE_ACCOUNT_OFFLINE, Res.drawable.leafdam_ic_offline, textTag = "account-offline")
        HeroCard {
            val scene = if (overview.unsent == 0) Res.drawable.leafdam_scene_all_done else Res.drawable.leafdam_scene_problem
            Artwork(scene, Modifier.fillMaxWidth().height(140.dp))
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.xs), Alignment.CenterHorizontally) {
                AppText(title, Modifier.tagged("sync-state"), TextRole.Section, align = TextAlign.Center)
                AppText(text, Modifier.tagged("sync-state-text"), TextRole.Supporting, align = TextAlign.Center)
            }
        }
        if (overview.checks.isEmpty()) return@ScreenScaffold
        SectionHead("확인할 식물")
        RowsCard {
            overview.checks.forEachIndexed { index, check ->
                if (index > 0) Hairline()
                MenuRow(
                    { picture(check) },
                    check.name,
                    "sync-check-${check.plantId}",
                    if (check.conflicts > 0) "확인이 필요한 기록 ${check.conflicts}건" else "보내지 못한 기록 ${check.stuck}건",
                ) { navigator.open(check.opens) }
            }
        }
    }
