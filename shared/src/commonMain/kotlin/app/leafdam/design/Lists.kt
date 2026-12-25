package app.leafdam.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp

/** The tag of the page itself, which tests scroll to reach what is not drawn yet. */
internal const val LIST_TAG = "page-list"

/**
 * [ScreenScaffold] for a page that may be long: only what is on screen is drawn, and photos further
 * down are not read. [pinned] stays above the list. [placeholders] stand in while [loading].
 */
@Composable
internal fun ListScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    loading: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    pinned: (@Composable () -> Unit)? = null,
    placeholders: @Composable ColumnScope.() -> Unit,
    content: LazyListScope.() -> Unit,
) {
    ScreenFrame(title, onBack, actions) {
        val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
        val side = gutter() + ((width - Dimens.maxContentWidth) / 2).coerceAtLeast(0.dp)
        val edges = PaddingValues(start = side, end = side, top = Dimens.contentTop, bottom = Dimens.snackbarClearance)
        if (loading) {
            Placeholders(Modifier.fillMaxWidth().padding(edges), placeholders)
            return@ScreenFrame
        }
        Column(Modifier.fillMaxSize()) {
            if (pinned != null) Column(Modifier.fillMaxWidth().padding(start = side, end = side, top = Spacing.md)) { pinned() }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().tagged(LIST_TAG),
                rememberLazyListState(),
                contentPadding = edges,
                verticalArrangement = Arrangement.spacedBy(Spacing.lg),
                content = content,
            )
        }
    }
}
