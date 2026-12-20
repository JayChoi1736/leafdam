package app.leafdam

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.UnsentChanges
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.data.leafdamDatabaseBuilder
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Process-wide objects the activity uses. Tests replace [clock] and close the database to simulate a restart. */
object LeafdamEnvironment {
    @Volatile
    var clock: AppClock = AppClock.System

    /** Account server from the build's local settings (docs/auth-client.md). Tests point it elsewhere. */
    @Volatile
    var serverConfig: ServerConfig = ServerConfig(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY, BuildConfig.GOOGLE_WEB_CLIENT_ID)

    /** Builds the Google sign-in for an activity; tests swap in a fake Credential Manager. */
    @Volatile
    var googleSignIn: (Context, String) -> GoogleIdTokens = { activity, clientId -> GoogleCredentials(activity, clientId) }

    /** Waiting changes per account (CF-5); the change queue replaces [UnsentChanges.None]. Tests swap in a fake. */
    @Volatile
    var unsentChanges: UnsentChanges = UnsentChanges.None

    /** HTTP engine of the account client; null is the platform engine. Tests answer with a fake server. */
    @Volatile
    var httpEngine: HttpClientEngine? = null

    private var database: LeafdamDatabase? = null
    private var accounts: Accounts? = null

    @Synchronized
    fun database(context: Context): LeafdamDatabase =
        database ?: leafdamDatabaseBuilder(context).buildLeafdamDatabase().also { database = it }

    @Synchronized
    fun closeDatabase() {
        database?.close()
        database = null
    }

    /** The account client, or null when no server is configured. Reads the stored session when first built. */
    @Synchronized
    fun accounts(context: Context): Accounts? {
        if (!serverConfig.remoteEnabled) return null
        return accounts ?: Accounts(serverConfig, KeystoreSecretStore(context), httpEngine).also { accounts = it }
    }

    /** Drops the account client as a process restart would; the session stays in the secure store. */
    @Synchronized
    fun closeAccounts() {
        accounts?.let { runBlocking { it.close() } }
        accounts = null
    }
}

class MainActivity : ComponentActivity() {
    /** Bumped on every resume so screens reload from the database after the app comes back. */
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
        val clock = LeafdamEnvironment.clock
        val accounts = LeafdamEnvironment.accounts(this)
        val unsent = LeafdamEnvironment.unsentChanges
        val config = LeafdamEnvironment.serverConfig
        // The Google button shows only with a web client ID (docs/auth-client.md).
        val google = if (config.googleEnabled) LeafdamEnvironment.googleSignIn(this, config.googleWebClientId) else null
        // The active partition follows the account (docs/account-partition.md); without a server it stays as stored.
        if (accounts != null) lifecycleScope.launch { followAccounts(accounts.state, AccountPartitions(database), unsent) }
        // WD-7: while the activity is started, today follows midnight and zone or clock changes at once.
        val today = mutableStateOf(clock.today())
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                todayUpdates(clock, timeChanges(this@MainActivity)).collect { today.value = it }
            }
        }
        setContent {
            val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
            BackHandler(enabled = navigator.canGoBack) { navigator.back() }
            // Each resume: the zone, clock or permission may have changed while the app was away.
            LaunchedEffect(resumeCount) { WateringReminders.sync(applicationContext) }
            // Every schedule write (save, complete, snooze, skip, record edit) moves or closes an occurrence,
            // and another partition has other plants to remind about.
            LaunchedEffect(database) {
                database.invalidationTracker.createFlow("watering_schedules", "active_account", emitInitialState = false)
                    .collect { WateringReminders.sync(applicationContext) }
            }
            App(
                database,
                photos,
                navigator,
                clock,
                resumeCount,
                today.value,
                NotificationUi(notificationsBlocked, ::openNotificationSettings, ::onScheduleSaved),
                accounts,
                google,
                unsent,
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
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }
}

/**
 * WD-7: a signal each time the system zone, the wall clock or the date changes. The receiver is
 * registered only while the flow is collected. These are system broadcasts, so it is not exported.
 */
private fun timeChanges(context: Context): Flow<Unit> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            trySend(Unit)
        }
    }
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_TIMEZONE_CHANGED)
        addAction(Intent.ACTION_TIME_CHANGED)
        addAction(Intent.ACTION_DATE_CHANGED)
    }
    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    awaitClose { context.unregisterReceiver(receiver) }
}
