package app.leafdam

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaScannerConnection
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue

// The system's own screens the app opens, used from outside the app as a person does, on every
// Android version the app supports (docs/compatibility.md).

private const val SYSTEM_WAIT_MILLIS = 20_000L

private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

internal fun runInShell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

/** Lets the app show notifications without its dialog. Before Android 13 there is no such permission to give. */
internal fun allowNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
}

private fun AccessibilityNodeInfo.withDescendants(): Sequence<AccessibilityNodeInfo> = sequence {
    yield(this@withDescendants)
    for (i in 0 until childCount) getChild(i)?.let { yieldAll(it.withDescendants()) }
}

/** Every node of every window on screen: on API 32 the window in front alone can stay unknown (`rootInActiveWindow` null). */
private fun nodesOnScreen(): Sequence<AccessibilityNodeInfo> {
    val automation = instrumentation.uiAutomation
    val needed = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    val info = automation.serviceInfo
    if (info.flags and needed != needed) automation.serviceInfo = info.apply { flags = flags or needed }
    return automation.windows.asSequence().mapNotNull { it.root }.flatMap { it.withDescendants() }
}

/** Waits for a node on screen that [matches]; says what the screen shows when none comes. */
private fun awaitSystemNode(what: String, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
    val deadline = System.currentTimeMillis() + SYSTEM_WAIT_MILLIS
    while (System.currentTimeMillis() < deadline) {
        nodesOnScreen().firstOrNull(matches)?.let { return it }
        Thread.sleep(200)
    }
    val shown = nodesOnScreen().mapNotNull { node -> (node.text ?: node.contentDescription)?.let { "${node.packageName}: $it" } }.toList()
    throw AssertionError("no $what; on screen: $shown")
}

/** Presses [button] (`permission_allow_button` or `permission_deny_button`) in the system's permission dialog. */
internal fun answerPermissionDialog(button: String) {
    val node = awaitSystemNode("permission dialog") { it.viewIdResourceName == "com.android.permissioncontroller:id/$button" }
    assertTrue("pressing $button", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
}

/** Puts a picture named [name] among the photos of the device, as a camera does, and returns its bytes. */
internal fun addPhotoToDevice(name: String): ByteArray {
    val context = instrumentation.targetContext
    val picture = ByteArrayOutputStream().also {
        Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()
    if (Build.VERSION.SDK_INT >= 29) {
        val photos = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        context.contentResolver.delete(photos, "${MediaStore.Images.Media.DISPLAY_NAME} = ?", arrayOf(name)) // of an earlier run
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = checkNotNull(context.contentResolver.insert(photos, values))
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(picture) }
        return picture
    }
    // Here the media store takes files only with the storage permission, which the app does not have and the shell does.
    val own = File(context.getExternalFilesDir(null), name).apply { writeBytes(picture) }
    val shared = "/sdcard/Pictures/$name"
    runInShell("cp ${own.path} $shared")
    own.delete()
    val listed = CountDownLatch(1)
    MediaScannerConnection.scanFile(context, arrayOf(shared), arrayOf("image/png")) { _, uri -> if (uri != null) listed.countDown() }
    assertTrue("the media store took $shared", listed.await(SYSTEM_WAIT_MILLIS, TimeUnit.MILLISECONDS))
    return picture
}

/** Touches the screen as a finger does; the document picker of API 30 ignores the shell's `input tap`, which names no tool. */
private fun touch(x: Float, y: Float) {
    val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
    val place = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
    val down = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, 1, arrayOf(finger), arrayOf(place), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        assertTrue("touching $x, $y", instrumentation.uiAutomation.injectInputEvent(event, true))
    }
}

/**
 * Touches the photo [name] in the picker the app opened, again when the picker has not [closed]: a list that is
 * still loading can move away under the first touch. The photo picker describes a picture by when it was taken,
 * newest first. The document picker of older versions names its file, API 29 only in the description.
 */
internal fun pickInSystemPicker(name: String, closed: () -> Boolean) {
    val app = instrumentation.targetContext.packageName
    repeat(3) {
        val photo = awaitSystemNode("photo '$name' in a picker") {
            it.packageName != app &&
                (it.text?.toString() == name || it.contentDescription?.startsWith(name) == true || it.contentDescription?.startsWith("Photo taken") == true)
        }
        val bounds = Rect().also(photo::getBoundsInScreen)
        touch(bounds.exactCenterX(), bounds.exactCenterY())
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            if (closed()) return
            Thread.sleep(100)
        }
    }
    throw AssertionError("the picker stayed open after three touches of '$name'")
}
