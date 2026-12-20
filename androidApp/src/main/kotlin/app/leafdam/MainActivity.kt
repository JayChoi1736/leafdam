package app.leafdam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.data.leafdamDatabaseBuilder

/** Process-wide objects the activity uses. Tests replace [clock] and close the database to simulate a restart. */
object LeafdamEnvironment {
    @Volatile
    var clock: AppClock = AppClock.System

    private var database: LeafdamDatabase? = null

    @Synchronized
    fun database(context: Context): LeafdamDatabase =
        database ?: leafdamDatabaseBuilder(context).buildLeafdamDatabase().also { database = it }

    @Synchronized
    fun closeDatabase() {
        database?.close()
        database = null
    }
}

class MainActivity : ComponentActivity() {
    /** Bumped on every resume so screens recompute "today" after the app comes back (zone may have changed). */
    private var resumeCount by mutableIntStateOf(0)

    /** Reminders cannot be shown now. Read again on every resume and after the permission answer. */
    private var notificationsBlocked by mutableStateOf(false)

    private val askNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { notificationsBlocked = !WateringReminders.canPost(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val database = LeafdamEnvironment.database(this)
        val photos = AndroidGrowthPhotos(this)
        setContent {
            val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
            BackHandler(enabled = navigator.canGoBack) { navigator.back() }
            // Each resume: the zone, clock or permission may have changed while the app was away.
            LaunchedEffect(resumeCount) { WateringReminders.sync(applicationContext) }
            // Every schedule write (save, complete, snooze, skip, record edit) moves or closes an occurrence.
            LaunchedEffect(database) {
                database.invalidationTracker.createFlow("watering_schedules", emitInitialState = false)
                    .collect { WateringReminders.sync(applicationContext) }
            }
            App(
                database,
                photos,
                navigator,
                LeafdamEnvironment.clock,
                resumeCount,
                NotificationUi(notificationsBlocked, ::openNotificationSettings, ::onScheduleSaved),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        notificationsBlocked = !WateringReminders.canPost(this)
        resumeCount++
    }

    /** NP-1: the first schedule save asks for the permission once; a denial leaves the notice on today's list. */
    private fun onScheduleSaved() {
        if (Build.VERSION.SDK_INT < 33 || !WateringReminders.shouldAskPermission(this)) return
        WateringReminders.markPermissionAsked(this)
        askNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
        }
        startActivity(intent)
    }
}
