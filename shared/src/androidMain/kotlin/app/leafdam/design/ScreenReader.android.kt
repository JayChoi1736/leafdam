package app.leafdam.design

import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun screenReaderOn(): Boolean = LocalContext.current.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
