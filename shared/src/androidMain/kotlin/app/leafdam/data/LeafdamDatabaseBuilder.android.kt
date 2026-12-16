package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase

fun leafdamDatabaseBuilder(context: Context): RoomDatabase.Builder<LeafdamDatabase> {
    val appContext = context.applicationContext
    return Room.databaseBuilder<LeafdamDatabase>(
        context = appContext,
        name = appContext.getDatabasePath(LEAFDAM_DATABASE_FILE).absolutePath,
    )
}
