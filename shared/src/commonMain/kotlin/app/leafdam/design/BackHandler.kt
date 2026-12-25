package app.leafdam.design

import androidx.compose.runtime.Composable

/** Runs [onBack] on the system's back gesture or button instead of what is under it, while [enabled]. */
@Composable
internal expect fun BackHandler(enabled: Boolean, onBack: () -> Unit)
