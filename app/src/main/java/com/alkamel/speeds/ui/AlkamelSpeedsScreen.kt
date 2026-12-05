package com.alkamel.speeds.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.alkamel.speeds.model.SpeedPreset
import com.alkamel.speeds.model.ThemeMode
import com.alkamel.speeds.ui.components.AlwaysOnVpnCard
import com.alkamel.speeds.ui.components.CustomSpeedCard
import com.alkamel.speeds.ui.components.HeroGaugeCard
import com.alkamel.speeds.ui.components.PresetEditorDialog
import com.alkamel.speeds.ui.components.PresetsSection
import com.alkamel.speeds.ui.components.SettingsBottomSheet
import com.alkamel.speeds.ui.components.TelemetryStrip
import com.example.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlkamelSpeedsScreen(
    uiState: SpeedLimiterUiState,
    snackbarHostState: SnackbarHostState,
    onToggleVpn: () -> Unit,
    onSelectPreset: (SpeedPreset) -> Unit,
    onAddPreset: (Long, String?) -> Unit,
    onUpdatePreset: (String, Long, String?) -> Unit,
    onDeletePreset: (String) -> Unit,
    onRestoreDefaultPresets: () -> Unit,
    onSplitModeChange: (Boolean) -> Unit,
    onUnifiedSpeedChange: (Long) -> Unit,
    onDownloadSpeedChange: (Long) -> Unit,
    onUploadSpeedChange: (Long) -> Unit,
    onAutoStartOnBootChange: (Boolean) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onCycleThemeMode: () -> Unit,
    onResetCounters: () -> Unit
) {
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editingPreset by remember { mutableStateOf<SpeedPreset?>(null) }

    val themeIcon = when (uiState.config.themeMode) {
        ThemeMode.SYSTEM -> Icons.Rounded.BrightnessAuto
        ThemeMode.LIGHT -> Icons.Rounded.LightMode
        ThemeMode.DARK -> Icons.Rounded.DarkMode
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_alkamel_logo),
                            contentDescription = stringResource(R.string.cd_app_logo),
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                        )
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.testTag("top_bar_title")
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onCycleThemeMode,
                        modifier = Modifier.testTag("theme_toggle_button")
                    ) {
                        Icon(
                            imageVector = themeIcon,
                            contentDescription = stringResource(R.string.cd_theme_toggle),
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                    IconButton(
                        onClick = { showSettingsSheet = true },
                        modifier = Modifier.testTag("settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.cd_open_settings),
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isExpandedLayout = maxWidth >= 720.dp

            if (isExpandedLayout) {
                // Canonical Two-Pane Adaptive Layout for tablets & foldables
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(0.46f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        HeroGaugeCard(
                            serviceState = uiState.serviceState,
                            config = uiState.config,
                            stats = uiState.trafficStats,
                            onTogglePower = onToggleVpn
                        )
                        TelemetryStrip(
                            stats = uiState.trafficStats,
                            onResetCounters = onResetCounters
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(0.54f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        PresetsSection(
                            presets = uiState.presets,
                            config = uiState.config,
                            onSelectPreset = onSelectPreset,
                            onAddPresetClick = { showAddDialog = true },
                            onEditPresetClick = { editingPreset = it },
                            onDeletePresetClick = { onDeletePreset(it.id) }
                        )
                        CustomSpeedCard(
                            config = uiState.config,
                            onSplitModeChange = onSplitModeChange,
                            onUnifiedSpeedChange = onUnifiedSpeedChange,
                            onDownloadSpeedChange = onDownloadSpeedChange,
                            onUploadSpeedChange = onUploadSpeedChange
                        )
                        AlwaysOnVpnCard()
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }
            } else {
                // Mobile-first compact layout
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item(key = "hero") {
                        HeroGaugeCard(
                            serviceState = uiState.serviceState,
                            config = uiState.config,
                            stats = uiState.trafficStats,
                            onTogglePower = onToggleVpn
                        )
                    }
                    item(key = "telemetry") {
                        TelemetryStrip(
                            stats = uiState.trafficStats,
                            onResetCounters = onResetCounters
                        )
                    }
                    item(key = "presets") {
                        PresetsSection(
                            presets = uiState.presets,
                            config = uiState.config,
                            onSelectPreset = onSelectPreset,
                            onAddPresetClick = { showAddDialog = true },
                            onEditPresetClick = { editingPreset = it },
                            onDeletePresetClick = { onDeletePreset(it.id) }
                        )
                    }
                    item(key = "custom_speed") {
                        CustomSpeedCard(
                            config = uiState.config,
                            onSplitModeChange = onSplitModeChange,
                            onUnifiedSpeedChange = onUnifiedSpeedChange,
                            onDownloadSpeedChange = onDownloadSpeedChange,
                            onUploadSpeedChange = onUploadSpeedChange
                        )
                    }
                    item(key = "always_on_vpn") {
                        AlwaysOnVpnCard()
                    }
                    item(key = "bottom_spacer") {
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        PresetEditorDialog(
            initialPreset = null,
            onDismiss = { showAddDialog = false },
            onSave = { speedKbps, customLabel ->
                onAddPreset(speedKbps, customLabel)
                showAddDialog = false
            }
        )
    }

    editingPreset?.let { preset ->
        PresetEditorDialog(
            initialPreset = preset,
            onDismiss = { editingPreset = null },
            onSave = { speedKbps, customLabel ->
                onUpdatePreset(preset.id, speedKbps, customLabel)
                editingPreset = null
            },
            onDelete = {
                onDeletePreset(preset.id)
                editingPreset = null
            }
        )
    }

    if (showSettingsSheet) {
        SettingsBottomSheet(
            config = uiState.config,
            onDismiss = { showSettingsSheet = false },
            onAutoStartOnBootChange = onAutoStartOnBootChange,
            onThemeModeChange = onThemeModeChange,
            onRestoreDefaultPresets = onRestoreDefaultPresets
        )
    }
}
