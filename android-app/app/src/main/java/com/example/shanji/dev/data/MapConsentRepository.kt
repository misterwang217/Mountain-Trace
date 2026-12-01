package com.example.shanji.dev.data

import android.content.Context

class MapConsentRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun isAccepted(): Boolean = runCatching {
        preferences.getInt(NOTICE_VERSION_KEY, 0) == CURRENT_NOTICE_VERSION &&
            preferences.getBoolean(ACCEPTED_KEY, false)
    }.getOrDefault(false)

    fun setAccepted(accepted: Boolean) {
        preferences.edit()
            .putBoolean(ACCEPTED_KEY, accepted)
            .putInt(NOTICE_VERSION_KEY, CURRENT_NOTICE_VERSION)
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "map_consent"
        const val ACCEPTED_KEY = "accepted"
        const val NOTICE_VERSION_KEY = "privacy_notice_version"
        const val CURRENT_NOTICE_VERSION = 1
    }
}
