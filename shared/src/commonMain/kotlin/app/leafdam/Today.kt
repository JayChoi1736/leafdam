package app.leafdam

import app.leafdam.schedule.epochDayAt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn

/** The day screens compute against (WD-1): today's date [epochDay] in the device zone [zone]. */
data class Today(val epochDay: Long, val zone: TimeZone)

/** WD-7: the longest wait between two checks of [todayUpdates], so a change nobody signaled shows within a minute. */
const val TODAY_RECHECK_MILLIS = 60_000L

/**
 * WD-7 (decided: at once): today while a screen stays open. Emits the current day on collection, then
 * again whenever the date or the zone differs from the last emission:
 *
 * - at the next local midnight, the start of tomorrow in the current zone (DST-aware), checked at least
 *   every [TODAY_RECHECK_MILLIS];
 * - at once on every [changes] signal (on Android: zone changed, clock set, date changed).
 *
 * Reads only [clock]; stored dates never change (WR-4).
 */
fun todayUpdates(clock: AppClock, changes: Flow<Unit>): Flow<Today> = channelFlow {
    val changed = Channel<Unit>(Channel.CONFLATED)
    launch { changes.collect { changed.send(Unit) } }
    while (true) {
        val now = clock.nowMillis()
        val zone = clock.zone()
        val day = epochDayAt(now, zone)
        send(Today(day, zone))
        val tomorrow = LocalDate.fromEpochDays(day + 1).atStartOfDayIn(zone).toEpochMilliseconds()
        withTimeoutOrNull((tomorrow - now).coerceIn(1, TODAY_RECHECK_MILLIS)) { changed.receive() }
    }
}.distinctUntilChanged()
