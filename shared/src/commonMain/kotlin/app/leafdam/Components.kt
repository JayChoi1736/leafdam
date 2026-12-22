package app.leafdam

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.SyncState
import app.leafdam.ui.MESSAGE_PHOTO_MISSING
import app.leafdam.ui.syncLabel
import kotlin.coroutines.cancellation.CancellationException

private val Green = Color(0xFF2E6B30)
private val TextColor = Color(0xFF1B1B1B)
private val SecondaryText = Color(0xFF4A4A4A)
private val ErrorColor = Color(0xFFB00020)
private val Outline = Color(0xFF8A8A8A)
private val Shape = RoundedCornerShape(8.dp)

private val TitleStyle = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextColor)
private val SectionStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
internal val BodyStyle = TextStyle(fontSize = 16.sp, color = TextColor)
internal val SecondaryStyle = TextStyle(fontSize = 15.sp, color = SecondaryText)
internal val ErrorStyle = TextStyle(fontSize = 15.sp, color = ErrorColor)

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier.semantics { heading() }, style = TitleStyle)
}

@Composable
internal fun Section(text: String) {
    BasicText(text, Modifier.padding(top = 12.dp).semantics { heading() }, style = SectionStyle)
}

@Composable
internal fun Card(
    tag: String,
    onClick: () -> Unit,
    clickLabel: String = "상세 보기",
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).border(1.dp, Outline, Shape)
            .clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
            .padding(12.dp).testTag(tag),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
internal fun ActionButton(
    text: String,
    tag: String,
    enabled: Boolean = true,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    description: String? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            .background(if (primary) Green else Color.White, Shape).border(1.dp, Green, Shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(horizontal = 8.dp, vertical = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text,
            style = TextStyle(
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = if (primary) Color.White else Green,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
internal fun LabeledField(
    label: String,
    value: String,
    tag: String,
    error: String?,
    keyboardType: KeyboardType = KeyboardType.Text,
    singleLine: Boolean = true,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(label, style = BodyStyle.copy(fontWeight = FontWeight.Bold))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                .border(if (error != null) 2.dp else 1.dp, if (error != null) ErrorColor else Outline, Shape)
                .padding(12.dp)
                .semantics {
                    contentDescription = label
                    if (error != null) error(error)
                }
                .testTag(tag),
            textStyle = BodyStyle,
            singleLine = singleLine,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboardType),
            // Masked on screen and marked as a password for accessibility services.
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        )
        error?.let { BasicText(it, Modifier.testTag("$tag-error"), style = ErrorStyle) }
    }
}

private class LoadedPhoto(val bitmap: ImageBitmap?)

/** Where a record stands on its way to the server; nothing when it is there or has no account. */
@Composable
internal fun SyncLine(state: SyncState?, tag: String) {
    if (state == null) return
    BasicText(syncLabel(state), Modifier.testTag(tag), style = if (state == SyncState.WAITING) SecondaryStyle else ErrorStyle)
}

/**
 * Photo [photoId], or [missingMessage] while its file cannot be opened; the record stays either
 * way. Read again when [reloadKey] changes, e.g. after the file came from the server.
 */
@Composable
internal fun PhotoView(
    photos: GrowthPhotos,
    photoId: String,
    description: String,
    tag: String,
    reloadKey: Int = 0,
    missingMessage: String = MESSAGE_PHOTO_MISSING,
) {
    val loaded = produceState<LoadedPhoto?>(null, photoId, reloadKey) {
        value = try {
            LoadedPhoto(photos.load(photoId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadedPhoto(null)
        }
    }.value ?: return
    val bitmap = loaded.bitmap
    if (bitmap == null) {
        BasicText(missingMessage, Modifier.testTag("$tag-missing"), style = ErrorStyle)
    } else {
        Image(bitmap, description, Modifier.size(160.dp).testTag(tag), contentScale = ContentScale.Crop)
    }
}
