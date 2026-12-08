package com.example.cfclean.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Small app-wide settings store backed by SharedPreferences.
 * Theme mode is exposed as Compose state so the UI recomposes on change.
 *
 * To add a setting: add a state property, load it in [load], and persist it in its setter.
 */
object AppSettings {
    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    private const val PREFS = "clean_cf_settings"
    private const val KEY_THEME = "theme_mode"

    var themeMode by mutableStateOf(THEME_SYSTEM)
        private set

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        themeMode = prefs.getString(KEY_THEME, THEME_SYSTEM) ?: THEME_SYSTEM
    }

    fun setThemeMode(context: Context, mode: String) {
        themeMode = mode
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME, mode)
            .apply()
    }
}
