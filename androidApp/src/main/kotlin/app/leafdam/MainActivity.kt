package app.leafdam

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.leafdam.auth.Accounts
import app.leafdam.auth.GoogleIdTokens
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidAccountExports
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.ChangeQueue
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.UnsentChanges
import app.leafdam.data.buildLeafdamDatabase
import app.leafdam.data.leafdamDatabaseBuilder
import app.leafdam.data.syncWhileOnline
import app.leafdam.design.ThemeSetting
import app.leafdam.design.windowColor
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Process-wide objects the activity uses. Tests replace [clock] and close the database to simulate a restart. */
object LeafdamEnvironment {
    @Volatile
    var clock: AppClock = AppClock.System

    /** Account server from the build's local settings (docs/auth-client.md). Tests point it elsewhere. */
    @Volatile
    var serverConfig: ServerConfig =
        ServerConfig(
            BuildConfig.SUPABASE_URL,
            BuildConfig.SUPABASE_ANON_KEY,
            BuildConfig.GOOGLE_WEB_CLIENT_ID,
            BuildConfig.EMAIL_SIGN_UP,
            BuildConfig.WITHDRAWAL_PAGE_URL,
        )

    /** Builds the Google sign-in for an activity; tests swap in a fake Credential Manager. */
    @Volatile
    var googleSignIn: (Context, String) -> GoogleIdTokens = { activity, clientId -> GoogleCredentials(activity, clientId) }

    /**
     * Waiting changes per account (CF-5). Null uses the change queue on the account server
     * ([changeQueue]); tests swap in a fake, which also keeps the queue from sending anything.
     */
    @Volatile
    var unsentChanges: UnsentChanges? = null

    /** Whether the device has a network now and after every change; tests simulate airplane mode with their own. */
    @Volatile
    var online: (Context) -> Flow<Boolean> = ::networkAvailable

    /** HTTP engine of the account client; null is the platform engine. Tests answer with a fake server. */
    @Volatile
    var httpEngine: HttpClientEngine? = null

    private var database: LeafdamDatabase? = null
    private var accounts: Accounts? = null
    private var changeQueue: ChangeQueue? = null

    @Synchronized
    fun database(context: Context): LeafdamDatabase =
        database ?: leafdamDatabaseBuilder(context).buildLeafdamDatabase().also { database = it }

    /**
     * Closes the database (tests). A system broadcast can start a reminder sync at any time; it is waited for, since
     * closing under it aborts it, or crashes the process when a query meets the closing pool.
     */
    fun closeDatabase() = runBlocking { WateringReminders.withoutSync(::closeDatabaseNow) }

    @Synchronized
    private fun closeDatabaseNow() {
        changeQueue = null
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
        changeQueue = null
        accounts?.let { runBlocking { it.close() } }
        accounts = null
    }

    /**
     * The one change queue of the process (docs/sync-push.md), sending with the account client's
     * session; null when no server is configured. A request the server refuses for the session
     * itself makes the account client check it at once (docs/withdrawal.md).
     */
    @Synchronized
    fun changeQueue(context: Context): ChangeQueue? {
        val client = accounts(context) ?: return null
        return changeQueue ?: ChangeQueue(database(context), SupabaseSyncServer(client.supabase) { client.sessionRefused() }, AndroidGrowthPhotos(context)) {
            clock.nowMillis()
        }.also { changeQueue = it }
    }
}

class MainActivity : ComponentActivity() {
    /** Bumped on every resume and after the server's changes came in, so screens reload from the database. */
    private var refreshCount by mutableIntStateOf(0)

    /** Reminders cannot be shown now. Read again on every resume and after the permission answer. */
    private var notificationsBlocked by mutableStateOf(false)

    /** The device has no screen for this app's notification settings; found out by asking for it. */
    private var notificationSettingsMissing by mutableStateOf(false)

    private val askNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { notificationsBlocked = !WateringReminders.canPost(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val theme = ThemePreferences.open(this)
        val recentPlaces = PlacePreferences.open(this)
        fitSystemBars(theme)
        val database = LeafdamEnvironment.database(this)
        val photos = AndroidGrowthPhotos(this)
        val clock = LeafdamEnvironment.clock
        val accounts = LeafdamEnvironment.accounts(this)
        // The change queue sends unless a test put its own waiting changes in.
        val queue = if (LeafdamEnvironment.unsentChanges == null) LeafdamEnvironment.changeQueue(this) else null
        val unsent = LeafdamEnvironment.unsentChanges ?: queue ?: UnsentChanges.None
        val config = LeafdamEnvironment.serverConfig
        // The Google button shows only with a web client ID (docs/auth-client.md).
        val google = if (config.googleEnabled) LeafdamEnvironment.googleSignIn(this, config.googleWebClientId) else null
        // The active partition follows the account (docs/account-partition.md); without a server it stays as stored.
        // An account the server deleted leaves this device with its photo files (docs/withdrawal.md).
        // The change queue sends on sign-in itself, but only with a connection (below), so a sign-in restored in
        // airplane mode leaves changes "waiting" instead of failing them; followAccounts sends only a test's fake.
        val sendOnSignIn = if (queue != null) UnsentChanges.None else unsent
        if (accounts != null) {
            lifecycleScope.launch { followAccounts(accounts.state, AccountPartitions(database), sendOnSignIn) { photos.delete(it) } }
        }
        // Sync without a live subscription (SV-3): each time the app comes to the screen, the device gets a
        // connection or an account signs in, everything waiting goes out and then the server's changes come in
        // (docs/sync-pull.md), then the files of photos this device lacks (docs/photo-storage.md); while on
        // screen, each new change and each due retry goes out too.
        if (accounts != null && queue != null) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    syncWhileOnline(
                        queue,
                        accounts.state,
                        LeafdamEnvironment.online(this@MainActivity),
                        onPulled = { pulled ->
                            pulled.droppedPhotoIds.forEach { photos.delete(it) }
                            if (pulled.changed) refreshCount++ // the screens show what came in
                        },
                        onPhotosFetched = { refreshCount++ },
                    )
                }
            }
        }
        // WD-7: while the activity is started, today follows midnight and zone or clock changes at once.
        val today = mutableStateOf(clock.today())
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                todayUpdates(clock, timeChanges(this@MainActivity)).collect { today.value = it }
            }
        }
        // Saving the signed-in account's records as a ZIP (docs/export-format.md) needs an account.
        val exports = if (accounts != null) AndroidAccountExports(this, database, photos) { clock.nowMillis() } else null
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        setContent {
            val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
            val dark = theme.isDark()
            SideEffect {
                fitSystemBars(theme)
                window.setBackgroundDrawable(windowColor(dark).toDrawable())
            }
            // Each resume (and pull): the zone, clock or permission may have changed while the app was away.
            LaunchedEffect(refreshCount) { WateringReminders.sync(applicationContext) }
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
                refreshCount,
                today.value,
                theme,
                recentPlaces,
                NotificationUi(notificationsBlocked, ::openNotificationSettings, ::onScheduleSaved, notificationSettingsMissing),
                accounts,
                google,
                unsent,
                exports,
                version = version,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        notificationsBlocked = !WateringReminders.canPost(this)
        refreshCount++
    }

    /** NP-1: the first schedule save asks for the permission once; a denial leaves the notice on today's list. */
    private fun onScheduleSaved() {
        if (Build.VERSION.SDK_INT < 33 || !WateringReminders.shouldAskPermission(this)) return
        WateringReminders.markPermissionAsked(this)
        askNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * The app draws behind both bars itself; only their icons follow the theme. The style asks for the
     * theme each time, because the library applies it again by itself when the configuration changes.
     */
    private fun fitSystemBars(theme: ThemeSetting) {
        val bars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { resources ->
            theme.isDark(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        }
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    }

    private fun openNotificationSettings() {
        notificationSettingsMissing = try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            false
        } catch (e: ActivityNotFoundException) {
            true
        }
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

/**
 * Whether the device has a default network, now and after every change (airplane mode, Wi-Fi off
 * and back). Only the system's network state; the server may still be out of reach, which the
 * change queue finds out by trying.
 */
private fun networkAvailable(context: Context): Flow<Boolean> = callbackFlow {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trySend(true)
        }

        override fun onLost(network: Network) {
            trySend(false)
        }
    }
    trySend(connectivity.activeNetwork != null)
    connectivity.registerDefaultNetworkCallback(callback)
    awaitClose { connectivity.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()
