package com.example.shanji.dev.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.data.AppPreferencesRepository
import com.example.shanji.dev.data.AppTheme

class AppSettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val preferencesRepository = AppPreferencesRepository(application)

    var theme by mutableStateOf(preferencesRepository.readTheme())
        private set

    fun selectTheme(theme: AppTheme) {
        preferencesRepository.setTheme(theme)
        this.theme = theme
    }
}
