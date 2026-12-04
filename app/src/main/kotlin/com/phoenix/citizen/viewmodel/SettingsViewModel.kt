package com.phoenix.citizen.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.phoenix.citizen.data.model.BackendStatus
import kotlinx.coroutines.Job
import com.phoenix.citizen.data.repository.DevicePrefs
import com.phoenix.citizen.data.repository.ReportRepository
import com.phoenix.citizen.util.AppLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = DevicePrefs(app)
    private val repo = ReportRepository(app)

    val language: StateFlow<String> = prefs.languageFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppLocale.storedChoice(app) ?: AppLocale.DEFAULT)
    val pushEnabled: StateFlow<Boolean> = prefs.pushEnabledFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val deviceHash: StateFlow<String> = prefs.deviceHashFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val reputationTier: StateFlow<String> = prefs.reputationTierFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, "new")

    private val _health = MutableStateFlow<BackendStatus>(BackendStatus.Checking)
    val health: StateFlow<BackendStatus> = _health.asStateFlow()
    private var healthJob: Job? = null

    init {
        viewModelScope.launch { prefs.getOrCreateDeviceHash() }
        pingHealth()
    }

    /**
     * Saves the choice. Returns true when it changed, so the screen recreates the Activity and the
     * new language shows at once. The mirror is written synchronously first: the recreated
     * Activity's attachBaseContext reads it before any coroutine could read DataStore.
     */
    fun setLanguage(code: String): Boolean {
        val changed = (AppLocale.storedChoice(getApplication()) ?: AppLocale.DEFAULT) != code
        AppLocale.storeChoice(getApplication(), code)
        viewModelScope.launch { prefs.setLanguage(code) }
        return changed
    }
    fun setPushEnabled(enabled: Boolean) { viewModelScope.launch { prefs.setPushEnabled(enabled) } }
    /** One bounded check; a new tap replaces a check still running. Never blocks anything else. */
    fun pingHealth() {
        healthJob?.cancel()
        _health.value = BackendStatus.Checking
        healthJob = viewModelScope.launch { _health.value = repo.fetchBackendStatus() }
    }
}
