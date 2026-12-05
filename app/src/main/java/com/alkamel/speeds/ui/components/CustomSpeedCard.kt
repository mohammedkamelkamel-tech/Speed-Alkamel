package com.alkamel.speeds.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.SpeedUnit
import com.alkamel.speeds.model.formatLimitKbps
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalAlkamelColors
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToLong

private const val SLIDER_MIN_KBPS = 64.0
private const val SLIDER_MAX_KBPS = 51_200.0 // 50 Mbps

@Composable
fun CustomSpeedCard(
    config: SpeedConfig,
    onSplitModeChange: (Boolean) -> Unit,
    onUnifiedSpeedChange: (Long) -> Unit,
    onDownloadSpeedChange: (Long) -> Unit,
    onUploadSpeedChange: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val extendedColors = LocalAlkamelColors.current

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.label_custom_speed),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            // Unified vs Split selector chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilterChip(
                    selected = !config.isSplitMode,
                    onClick = { onSplitModeChange(false) },
                    label = { Text(stringResource(R.string.mode_unified)) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_unified_chip")
                )
                FilterChip(
                    selected = config.isSplitMode,
                    onClick = { onSplitModeChange(true) },
                    label = { Text(stringResource(R.string.mode_split)) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_split_chip")
                )
            }

            // Primary slider (Download or Unified)
            SpeedControlBlock(
                title = if (config.isSplitMode) {
                    stringResource(R.string.label_download)
                } else {
                    "${stringResource(R.string.label_download)} و ${stringResource(R.string.label_upload)}"
                },
                currentKbps = config.downloadLimitKbps,
                accentColor = extendedColors.downloadAccent,
                icon = Icons.Rounded.ArrowDownward,
                tagPrefix = "download",
                onSpeedChanged = { kbps ->
                    if (config.isSplitMode) onDownloadSpeedChange(kbps) else onUnifiedSpeedChange(kbps)
                }
            )

            // Secondary Upload slider when Split Mode is enabled
            AnimatedVisibility(visible = config.isSplitMode) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SpeedControlBlock(
                        title = stringResource(R.string.label_upload),
                        currentKbps = config.uploadLimitKbps,
                        accentColor = extendedColors.uploadAccent,
                        icon = Icons.Rounded.ArrowUpward,
                        tagPrefix = "upload",
                        onSpeedChanged = onUploadSpeedChange
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeedControlBlock(
    title: String,
    currentKbps: Long,
    accentColor: Color,
    icon: ImageVector,
    tagPrefix: String,
    onSpeedChanged: (Long) -> Unit
) {
    var selectedUnit by remember {
        mutableStateOf(if (currentKbps >= 1024L) SpeedUnit.MBPS else SpeedUnit.KBPS)
    }
    var textValue by remember { mutableStateOf("") }

    LaunchedEffect(currentKbps, selectedUnit) {
        textValue = when {
            currentKbps <= 0L -> ""
            selectedUnit == SpeedUnit.MBPS -> {
                val mbps = currentKbps.toDouble() / 1024.0
                if (mbps % 1.0 == 0.0) mbps.toLong().toString()
                else String.format(java.util.Locale.US, "%.2f", mbps).trimEnd('0').trimEnd('.')
            }
            else -> currentKbps.toString()
        }
    }

    val sliderPosition = kbpsToSliderFraction(currentKbps)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = formatLimitKbps(currentKbps),
                fontFamily = if (currentKbps > 0L) {
                    JetBrainsMonoFontFamily
                } else {
                    MaterialTheme.typography.titleSmall.fontFamily
                },
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = accentColor
            )
        }

        // Smooth logarithmic slider (0f..1f maps to 64 Kbps..50 Mbps, 1.0f = Unlimited)
        Slider(
            value = sliderPosition,
            onValueChange = { fraction ->
                val newKbps = sliderFractionToKbps(fraction)
                onSpeedChanged(newKbps)
            },
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = accentColor,
                activeTrackColor = accentColor,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("${tagPrefix}_speed_slider")
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "64 Kbps",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "1 Mbps",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "5 Mbps",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.label_unlimited),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Direct numeric entry + Kbps/Mbps toggle + Apply button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = textValue,
                onValueChange = { raw ->
                    textValue = raw.filter { it.isDigit() || it == '.' }
                },
                placeholder = { Text(stringResource(R.string.hint_enter_speed)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Decimal,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        applyNumericInput(textValue, selectedUnit, onSpeedChanged)
                    }
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("${tagPrefix}_numeric_input")
            )

            FilterChip(
                selected = selectedUnit == SpeedUnit.KBPS,
                onClick = { selectedUnit = SpeedUnit.KBPS },
                label = { Text("Kbps") },
                modifier = Modifier.testTag("${tagPrefix}_unit_kbps")
            )

            FilterChip(
                selected = selectedUnit == SpeedUnit.MBPS,
                onClick = { selectedUnit = SpeedUnit.MBPS },
                label = { Text("Mbps") },
                modifier = Modifier.testTag("${tagPrefix}_unit_mbps")
            )

            Button(
                onClick = { applyNumericInput(textValue, selectedUnit, onSpeedChanged) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.testTag("${tagPrefix}_apply_button")
            ) {
                Text(stringResource(R.string.btn_apply))
            }
        }
    }
}

private fun applyNumericInput(
    textValue: String,
    unit: SpeedUnit,
    onSpeedChanged: (Long) -> Unit
) {
    val trimmed = textValue.trim()
    if (trimmed.isEmpty() || trimmed == "0") {
        onSpeedChanged(0L)
        return
    }
    val parsed = trimmed.toDoubleOrNull() ?: return
    if (parsed <= 0.0) {
        onSpeedChanged(0L)
        return
    }
    val kbps = (parsed * unit.multiplierKbps).roundToLong().coerceIn(16L, 1_024_000L)
    onSpeedChanged(kbps)
}

private fun kbpsToSliderFraction(kbps: Long): Float {
    if (kbps <= 0L) return 1f
    val clamped = kbps.toDouble().coerceIn(SLIDER_MIN_KBPS, SLIDER_MAX_KBPS)
    val logRatio = ln(clamped / SLIDER_MIN_KBPS) / ln(SLIDER_MAX_KBPS / SLIDER_MIN_KBPS)
    return (logRatio * 0.96).toFloat().coerceIn(0f, 0.96f)
}

private fun sliderFractionToKbps(fraction: Float): Long {
    if (fraction >= 0.975f) return 0L // Unlimited at far end
    val normalized = (fraction / 0.96f).coerceIn(0f, 1f).toDouble()
    val rawKbps = SLIDER_MIN_KBPS * (SLIDER_MAX_KBPS / SLIDER_MIN_KBPS).pow(normalized)
    // Snap cleanly to nice increments for crisp UX
    return when {
        rawKbps < 256.0 -> ((rawKbps / 16.0).roundToLong() * 16L).coerceAtLeast(64L)
        rawKbps < 1024.0 -> (rawKbps / 32.0).roundToLong() * 32L
        rawKbps < 5120.0 -> (rawKbps / 128.0).roundToLong() * 128L
        else -> (rawKbps / 512.0).roundToLong() * 512L
    }
}
