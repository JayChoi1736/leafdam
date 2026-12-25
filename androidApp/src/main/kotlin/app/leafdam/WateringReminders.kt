package app.leafdam

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.schedule.Occurrence
import app.leafdam.schedule.epochDayAt
import app.leafdam.schedule.openOccurrence
import app.leafdam.schedule.reminderTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Watering reminders on Android (docs/notifications.md). Every entry point (app start and resume, schedule
 * changes, the reminder alarm, boot, zone or clock change) calls [sync], which recomputes every schedule
 * of the active partition (docs/account-partition.md) from the database with the current clock and zone:
 *
 * - one alarm per plant, keyed by plant id, so setting it again replaces the old one (N-3);
 * - when the rule says "now", the reminder is shown if notifications are allowed; the occurrence is
 *   recorded as notified just before posting, so no later sync shows it again (NP-8);
 * - while notifications are blocked nothing is recorded, so allowing later the same day still shows the
 *   missed reminder once (NP-3).
 *
 * NP-5: alarms are inexact ([AlarmManager.setAndAllowWhileIdle]) and need no exact-alarm permission.
 * Android does not promise a delay bound for them; the 15-minute target is not guaranteed.
 */
object WateringReminders {
    const val CHANNEL_ID = "watering"
    const val PREFS_NAME = "watering_reminders"
    private const val ACTION_REMIND = "app.leafdam.action.WATERING_REMINDER"
    private const val KEY_NOTIFIED = "notified" // "plantId:dueEpochDay"
    private const val LEAF_GREEN = 0xFF08764A.toInt() // `primary` of the light theme, for the circle beside the app's name
    private const val KEY_ALARMS = "alarms" // "plantId:dueEpochDay:triggerMillis", the alarms set by the last sync
    private const val KEY_PERMISSION_ASKED = "permission_asked"

    /** Keeps notified records this many days past their due date; older ones can never fire again. */
    private const val KEEP_NOTIFIED_DAYS = 2

    private val lock = Mutex()

    /** Runs [block] while no [sync] runs. */
    suspend fun <T> withoutSync(block: () -> T): T = lock.withLock { block() }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** True when a reminder posted now would be shown: permission granted (API 33+), app and channel not turned off. */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** NP-1: the permission is asked once, on the first schedule save. */
    fun shouldAskPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs(context).getBoolean(KEY_PERMISSION_ASKED, false)

    fun markPermissionAsked(context: Context) {
        prefs(context).edit { putBoolean(KEY_PERMISSION_ASKED, true) }
    }

    /** Recomputes every reminder now. Safe to call any number of times; the end state is the same. */
    suspend fun sync(context: Context) = lock.withLock {
        val app = context.applicationContext
        // Created up front so the user can find "물주기 알림" in settings before the first reminder.
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "물주기 알림", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val clock = LeafdamEnvironment.clock
        val database = LeafdamEnvironment.database(app)
        val now = clock.nowMillis()
        val zone = clock.zone()
        val prefs = prefs(app)
        val notified = prefs.getStringSet(KEY_NOTIFIED, emptySet())!!.mapNotNull(::parseOccurrence).toMutableSet()
        val previousAlarms = prefs.getStringSet(KEY_ALARMS, emptySet())!!.mapNotNull { it.substringBefore(':').toLongOrNull() }
        val allowed = canPost(app)
        val plants = PlantRepository(database)
        val alarms = mutableSetOf<String>()
        val schedules = WateringScheduleRepository(database).getAll()

        for (schedule in schedules) {
            val occurrence = schedule.openOccurrence
            val at = reminderTrigger(schedule, now, zone, notified)
            when {
                at == null -> cancelAlarm(app, schedule.plantId)
                at > now -> {
                    setAlarm(app, schedule.plantId, at)
                    alarms += "${schedule.plantId}:${occurrence.dueEpochDay}:$at"
                }
                allowed -> {
                    cancelAlarm(app, schedule.plantId)
                    val name = plants.get(schedule.plantId)?.name ?: continue
                    // Recorded before posting: if the process dies in between, the reminder is lost, never doubled (N-3).
                    notified += occurrence
                    saveNotified(prefs, notified)
                    if (!post(app, schedule.plantId, name)) notified -= occurrence
                }
                else -> cancelAlarm(app, schedule.plantId)
            }
        }
        val scheduled = schedules.map { it.plantId }.toSet()
        previousAlarms.filterNot { it in scheduled }.forEach { cancelAlarm(app, it) }
        // Shown reminders of plants outside the active partition (another account's, after a switch) are taken back
        // (ACC-03, ACC-05), however old. What is on screen comes from the system: a notified record is dropped
        // KEEP_NOTIFIED_DAYS after its due day while its notification stays until dismissed. The records still
        // count, because a post is listed only once the system has handled it.
        val manager = app.getSystemService(NotificationManager::class.java)
        val keep = scheduled.map { it.hashCode() }.toSet()
        val shown = manager.activeNotifications.filter { it.notification.channelId == CHANNEL_ID }.map { it.id } +
            notified.map { it.plantId.hashCode() }
        shown.toSet().filterNot { it in keep }.forEach { manager.cancel(it) }

        val oldest = epochDayAt(now, zone) - KEEP_NOTIFIED_DAYS
        notified.removeAll { it.dueEpochDay < oldest }
        saveNotified(prefs, notified)
        prefs.edit(commit = true) { putStringSet(KEY_ALARMS, alarms) }
    }

    private fun saveNotified(prefs: SharedPreferences, notified: Set<Occurrence>) {
        prefs.edit(commit = true) { putStringSet(KEY_NOTIFIED, notified.map { "${it.plantId}:${it.dueEpochDay}" }.toSet()) }
    }

    /** Debug view of the alarms the last [sync] set: plant id to (due epoch day, trigger millis). */
    fun pendingAlarms(context: Context): Map<Long, Pair<Long, Long>> =
        prefs(context).getStringSet(KEY_ALARMS, emptySet())!!.associate {
            val (plant, due, at) = it.split(':').map(String::toLong)
            plant to (due to at)
        }

    /** Occurrences already shown. */
    fun notified(context: Context): Set<Occurrence> =
        prefs(context).getStringSet(KEY_NOTIFIED, emptySet())!!.mapNotNull(::parseOccurrence).toSet()

    /** Whether the alarm of [plantId] is registered with the system right now. */
    fun hasAlarm(context: Context, plantId: Long): Boolean =
        PendingIntent.getBroadcast(context, 0, alarmIntent(context, plantId), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null

    private fun parseOccurrence(value: String): Occurrence? {
        val parts = value.split(':')
        val plant = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val due = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return Occurrence(plant, due)
    }

    private fun alarmIntent(context: Context, plantId: Long): Intent =
        Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ACTION_REMIND)
            // The data URI makes one PendingIntent identity per plant; setting it again replaces the old alarm.
            .setData("leafdam://watering/$plantId".toUri())

    private fun setAlarm(context: Context, plantId: Long, atMillis: Long) {
        val pending = PendingIntent.getBroadcast(
            context, 0, alarmIntent(context, plantId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
    }

    private fun cancelAlarm(context: Context, plantId: Long) {
        val pending = PendingIntent.getBroadcast(
            context, 0, alarmIntent(context, plantId), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        context.getSystemService(AlarmManager::class.java).cancel(pending)
        pending.cancel()
    }

    /** Shows the reminder of plant [plantId]; one notification id per plant. False if the system refused it. */
    private fun post(context: Context, plantId: Long, plantName: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_watering)
            .setColor(LEAF_GREEN)
            .setContentTitle("물 줄 날이에요")
            .setContentText("${plantName}에 물을 주세요.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            manager.notify(plantId.hashCode(), notification)
            true
        } catch (e: SecurityException) {
            false // permission revoked between canPost and notify; the same-day retry stays possible
        }
    }
}

/** Runs [WateringReminders.sync] off the main thread and keeps the receiver alive until it ends. */
private fun BroadcastReceiver.syncAsync(context: Context) {
    val pending = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
        try {
            WateringReminders.sync(context)
        } finally {
            pending.finish()
        }
    }
}

/** The reminder alarm of one plant. The sync decides whether its occurrence is still due now. */
class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = syncAsync(context)
}

/** N-4: boot, app update, zone and clock changes recompute reminders without opening the app. */
class ReminderRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            -> syncAsync(context)
        }
    }
}
