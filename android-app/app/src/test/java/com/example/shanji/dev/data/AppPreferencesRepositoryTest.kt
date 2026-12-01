package com.example.shanji.dev.data

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AppPreferencesRepositoryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("app_preferences", Context.MODE_PRIVATE)

    @Before fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @After fun clearPreferencesAfterTest() {
        preferences.edit().clear().commit()
    }

    @Test fun missingThemeDefaultsToSystem() {
        assertEquals(AppTheme.SYSTEM, AppPreferencesRepository(context).readTheme())
    }

    @Test fun eachThemePersistsForANewRepositoryInstance() {
        AppTheme.entries.forEach { theme ->
            AppPreferencesRepository(context).setTheme(theme)
            assertEquals(theme, AppPreferencesRepository(context).readTheme())
        }
    }

    @Test fun unknownStoredThemeFallsBackToSystem() {
        preferences.edit().putString("theme", "SEPIA").commit()

        assertEquals(AppTheme.SYSTEM, AppPreferencesRepository(context).readTheme())
    }
}
