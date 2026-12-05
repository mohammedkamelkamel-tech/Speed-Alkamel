package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.alkamel.speeds.R
import com.alkamel.speeds.ui.AlkamelSpeedsScreen
import com.alkamel.speeds.ui.SpeedLimiterViewModel
import com.alkamel.speeds.vpn.SpeedLimiterVpnService
import com.example.ui.theme.AlkamelSpeedsTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: SpeedLimiterViewModel = viewModel()
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val context = LocalContext.current
            val lifecycleOwner = LocalLifecycleOwner.current
            val snackbarHostState = remember { SnackbarHostState() }
            val coroutineScope = rememberCoroutineScope()

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        SpeedLimiterVpnService.syncState(context)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            val vpnDeniedMessage = context.getString(R.string.msg_vpn_permission_denied)

            val vpnConsentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == Activity.RESULT_OK) {
                    viewModel.startVpnService()
                } else {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(vpnDeniedMessage)
                    }
                }
            }

            fun requestVpnAndStart() {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    vpnConsentLauncher.launch(prepareIntent)
                } else {
                    viewModel.startVpnService()
                }
            }

            val notificationPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) {
                requestVpnAndStart()
            }

            fun handleToggleVpn() {
                if (uiState.isRunning || uiState.isStarting) {
                    viewModel.stopVpnService()
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            return
                        }
                    }
                    requestVpnAndStart()
                }
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                AlkamelSpeedsTheme(themeMode = uiState.config.themeMode) {
                    AlkamelSpeedsScreen(
                        uiState = uiState,
                        snackbarHostState = snackbarHostState,
                        onToggleVpn = ::handleToggleVpn,
                        onSelectPreset = viewModel::selectPreset,
                        onAddPreset = viewModel::addPreset,
                        onUpdatePreset = viewModel::updatePreset,
                        onDeletePreset = viewModel::deletePreset,
                        onRestoreDefaultPresets = viewModel::restoreDefaultPresets,
                        onSplitModeChange = viewModel::setSplitMode,
                        onUnifiedSpeedChange = viewModel::setUnifiedSpeed,
                        onDownloadSpeedChange = viewModel::setDownloadSpeed,
                        onUploadSpeedChange = viewModel::setUploadSpeed,
                        onAutoStartOnBootChange = viewModel::setAutoStartOnBoot,
                        onThemeModeChange = viewModel::setThemeMode,
                        onCycleThemeMode = viewModel::cycleThemeMode,
                        onResetCounters = viewModel::resetSessionCounters
                    )
                }
            }
        }
    }
}
