package app.leafdam.design

import androidx.compose.runtime.Composable

/**
 * Light icons in the system's bars for a screen that is dark in either theme, until it is left.
 * Set again whenever [key] changes, which is when the activity fits the bars to the theme.
 */
@Composable
internal expect fun LightBarIcons(key: Any?)
