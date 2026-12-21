package app.leafdam

import android.content.Context
import androidx.room.useReaderConnection
import kotlinx.coroutines.runBlocking

/** The single number [sql] reads from the app's Room file, e.g. a `SELECT COUNT(*)`. */
internal fun countRows(context: Context, sql: String): Int = runBlocking {
    LeafdamEnvironment.database(context).useReaderConnection { connection ->
        connection.usePrepared(sql) {
            it.step()
            it.getLong(0).toInt()
        }
    }
}

/** Plants of [userId] and their changes waiting in the queue, as stored on this device. */
internal fun localRowsOf(context: Context, userId: String): Pair<Int, Int> =
    countRows(context, "SELECT COUNT(*) FROM plants WHERE user_id = '$userId'") to
        countRows(context, "SELECT COUNT(*) FROM sync_queue WHERE user_id = '$userId'")
