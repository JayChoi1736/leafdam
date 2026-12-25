package app.leafdam

import android.content.Context
import androidx.core.content.edit

/** Stores the order of [RecentPlaces] (docs/plant-screens.md). */
object PlacePreferences {
    const val PREFS_NAME = "leafdam-places"
    private const val KEY_PLANT_IDS = "recent-plant-ids"

    fun open(context: Context): RecentPlaces {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_PLANT_IDS, null).orEmpty().split(',').mapNotNull(String::toLongOrNull)
        return RecentPlaces(stored) { ids -> prefs.edit { putString(KEY_PLANT_IDS, ids.joinToString(",")) } }
    }
}
