package app.leafdam

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val database = LeafdamEnvironment.database(this)
        val photos = AndroidGrowthPhotos(this)
        setContent {
            val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
            BackHandler(enabled = navigator.canGoBack) { navigator.back() }
            App(database, photos, navigator, LeafdamEnvironment.clock, resumeCount)
        }
    }

    override fun onResume() {
        super.onResume()
        resumeCount++
    }
}
