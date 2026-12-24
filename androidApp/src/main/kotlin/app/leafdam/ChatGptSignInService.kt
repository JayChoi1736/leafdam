package app.leafdam

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.leafdam.chatgpt.AndroidChatGpts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val CHANNEL = "chatgpt-sign-in"
private const val NOTIFICATION = 7101

/** Brings the app back with its screens as they were; whatever covers them in the same task, such as the browser tab, closes. */
private fun toFront(context: Context) = Intent(context, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/** Opens ChatGPT's sign-in pages in a Custom Tab while the activity is on screen, and comes back when the browser is done. */
internal fun ComponentActivity.followSignInPages(chatGpts: AndroidChatGpts) {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            chatGpts.pagesToOpen.collect { page ->
                // Before the browser covers the app: from the background Android would not allow the service to start.
                startForegroundService(Intent(this@followSignInPages, ChatGptSignInService::class.java))
                page.opened.complete(
                    try {
                        CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF).build()
                            .launchUrl(this@followSignInPages, Uri.parse(page.address))
                        true
                    } catch (e: ActivityNotFoundException) {
                        false
                    },
                )
            }
        }
    }
    // Collected while the browser covers the activity: it is still alive then, and may start itself because it is in the same task.
    lifecycleScope.launch { chatGpts.browserReturned.collect { startActivity(toFront(this@followSignInPages)) } }
}

/**
 * Keeps the app's process running while the browser covers it. Without this Android freezes the app after a few seconds
 * in the background, and the callback on 127.0.0.1 would never be answered. It holds no data and ends with the sign-in.
 */
class ChatGptSignInService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION, notification())
        }
        scope.launch {
            LeafdamEnvironment.chatGpts(this@ChatGptSignInService).awaitSignInsDone()
            stopSelf(startId)
        }
        // If the process dies, its listener is gone: do not come back. The connection screen says so next time.
        return START_NOT_STICKY
    }

    override fun onDestroy() = scope.cancel()

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "ChatGPT 로그인 진행", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_watering)
            .setContentTitle("ChatGPT 로그인을 기다리는 중")
            .setContentText("브라우저에서 로그인을 마치면 잎담으로 돌아와요.")
            .setContentIntent(PendingIntent.getActivity(this, 0, toFront(this), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build()
    }
}

/** The link on the page after the sign-in. It only brings the app back; the result came over 127.0.0.1. */
class ChatGptReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(toFront(this))
        finish()
    }
}
