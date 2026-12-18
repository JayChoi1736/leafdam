package app.leafdam

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test

class MainActivityTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchShowsEmptyComposeScreen() {
        compose.onNodeWithTag(APP_ROOT_TAG).assertIsDisplayed()
        compose.onNodeWithText(APP_NAME).assertIsDisplayed()
    }
}
