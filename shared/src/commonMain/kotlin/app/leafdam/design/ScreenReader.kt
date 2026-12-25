package app.leafdam.design

import androidx.compose.runtime.Composable

/** Whether the user finds their way by touch and speech, as with TalkBack. */
@Composable
internal expect fun screenReaderOn(): Boolean
