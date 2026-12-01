package com.example.shanji.dev.ui

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.example.shanji.dev.data.AppPreferencesRepository
import com.example.shanji.dev.data.AppTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AppSettingsViewModelTest {
    private val application get() = RuntimeEnvironment.getApplication()
    private val preferences get() = application.getSharedPreferences("app_preferences", Context.MODE_PRIVATE)

    @Before fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @After fun clearPreferencesAfterTest() {
        preferences.edit().clear().commit()
    }

    @Test fun startsWithSystemThemeAndSelectionUpdatesStateAndStorage() {
        val viewModel = AppSettingsViewModel(application)

        assertEquals(AppTheme.SYSTEM, viewModel.theme)
        viewModel.selectTheme(AppTheme.DARK)

        assertEquals(AppTheme.DARK, viewModel.theme)
        assertEquals(AppTheme.DARK, AppPreferencesRepository(application).readTheme())
    }
}
