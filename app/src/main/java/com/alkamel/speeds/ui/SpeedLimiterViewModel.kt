package com.alkamel.speeds.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alkamel.speeds.AlkamelSpeedsApp
import com.alkamel.speeds.data.SpeedLimiterRuntimeState
import com.alkamel.speeds.data.SpeedPreferencesStore
import com.alkamel.speeds.model.DefaultSpeedPresets
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.SpeedPreset
import com.alkamel.speeds.model.ThemeMode
import com.alkamel.speeds.model.TrafficStats
import com.alkamel.speeds.model.VpnServiceState
import com.alkamel.speeds.vpn.SpeedLimiterVpnService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SpeedLimiterUiState(
    val config: SpeedConfig = SpeedConfig(),
    val presets: List<SpeedPreset> = DefaultSpeedPresets.items,
    val serviceState: VpnServiceState = VpnServiceState.STOPPED,
    val trafficStats: TrafficStats = TrafficStats()
) {
    val isRunning: Boolean get() = serviceState == VpnServiceState.RUNNING
    val isStarting: Boolean get() = serviceState == VpnServiceState.STARTING
}

class SpeedLimiterViewModel(application: Application) : AndroidViewModel(application) {

    private val store: SpeedPreferencesStore =
        (application as? AlkamelSpeedsApp)?.preferencesStore
            ?: SpeedPreferencesStore(application.applicationContext)

    val uiState: StateFlow<SpeedLimiterUiState> = combine(
        store.configFlow,
        store.presetsFlow,
        SpeedLimiterRuntimeState.serviceState,
        SpeedLimiterRuntimeState.trafficStats
    ) { config, presets, serviceState, trafficStats ->
        SpeedLimiterUiState(
            config = config,
            presets = presets,
            serviceState = serviceState,
            trafficStats = trafficStats
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SpeedLimiterUiState()
    )

    fun selectPreset(preset: SpeedPreset) {
        viewModelScope.launch {
            store.setUnifiedSpeed(preset.speedKbps)
        }
    }

    fun setUnifiedSpeed(speedKbps: Long) {
        viewModelScope.launch {
            store.setUnifiedSpeed(speedKbps)
        }
    }

    fun setDownloadSpeed(speedKbps: Long) {
        viewModelScope.launch {
            store.setDownloadSpeed(speedKbps)
        }
    }

    fun setUploadSpeed(speedKbps: Long) {
        viewModelScope.launch {
            store.setUploadSpeed(speedKbps)
        }
    }

    fun setSplitMode(enabled: Boolean) {
        viewModelScope.launch {
            store.setSplitMode(enabled)
        }
    }

    fun addPreset(speedKbps: Long, customLabel: String?) {
        viewModelScope.launch {
            store.addPreset(speedKbps, customLabel)
        }
    }

    fun updatePreset(presetId: String, speedKbps: Long, customLabel: String?) {
        viewModelScope.launch {
            store.updatePreset(presetId, speedKbps, customLabel)
        }
    }

    fun deletePreset(presetId: String) {
        viewModelScope.launch {
            store.deletePreset(presetId)
        }
    }

    fun restoreDefaultPresets() {
        viewModelScope.launch {
            store.restoreDefaultPresets()
        }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch {
            store.setAutoStartOnBoot(enabled)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            store.setThemeMode(mode)
        }
    }

    fun cycleThemeMode() {
        val next = when (uiState.value.config.themeMode) {
            ThemeMode.SYSTEM -> ThemeMode.DARK
            ThemeMode.DARK -> ThemeMode.LIGHT
            ThemeMode.LIGHT -> ThemeMode.SYSTEM
        }
        setThemeMode(next)
    }

    fun resetSessionCounters() {
        SpeedLimiterRuntimeState.resetSessionCounters()
    }

    fun startVpnService() {
        SpeedLimiterVpnService.start(getApplication())
    }

    fun stopVpnService() {
        SpeedLimiterVpnService.stop(getApplication())
    }
}
