package app.leafdam

import android.content.Context
import app.leafdam.design.ThemeMode
import app.leafdam.design.ThemeSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The theme choice, kept on this device only (docs/design.md). An unknown or missing value follows the system. */
object ThemePreferences {
    const val PREFS_NAME = "leafdam-appearance"
    private const val KEY_MODE = "theme-mode"

    fun open(context: Context): ThemeSetting {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = ThemeMode.entries.firstOrNull { it.name == prefs.getString(KEY_MODE, null) } ?: ThemeMode.SYSTEM
        return ThemeSetting(stored) { mode -> withContext(Dispatchers.IO) { prefs.edit().putString(KEY_MODE, mode.name).commit() } }
    }
}
