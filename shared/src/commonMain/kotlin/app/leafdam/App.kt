package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag

const val APP_NAME = "잎담"
const val APP_ROOT_TAG = "app-root"

/** Empty placeholder screen. Real screens replace the body in later cards. */
@Composable
fun App() {
    Box(
        modifier = Modifier.fillMaxSize().background(Color.White).testTag(APP_ROOT_TAG),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(APP_NAME)
    }
}
