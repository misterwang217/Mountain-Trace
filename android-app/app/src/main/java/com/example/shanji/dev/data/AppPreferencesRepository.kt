package com.example.shanji.dev.data

import android.content.Context

enum class AppTheme { SYSTEM, LIGHT, DARK }

class AppPreferencesRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun readTheme(): AppTheme = preferences.getString(THEME_KEY, null)
        ?.let { value -> runCatching { AppTheme.valueOf(value) }.getOrDefault(AppTheme.SYSTEM) }
        ?: AppTheme.SYSTEM

    fun setTheme(theme: AppTheme) {
        preferences.edit().putString(THEME_KEY, theme.name).apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "app_preferences"
        const val THEME_KEY = "theme"
    }
}
