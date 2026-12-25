package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp

/** How far a form in [count] steps has come. [step] counts from 1. */
@Composable
internal fun StepProgress(step: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().tagged("step-$step").announced().clearAndSetSemantics { contentDescription = "${count}단계 중 ${step}단계" },
        Arrangement.spacedBy(Spacing.md),
    ) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.xs)) {
            repeat(count) { index ->
                Box(Modifier.weight(1f).height(5.dp).clip(Corners.pill).background(if (index < step) colors.primary else colors.outlineVariant))
            }
        }
        AppText("$step / $count 단계", role = TextRole.Supporting)
    }
}
