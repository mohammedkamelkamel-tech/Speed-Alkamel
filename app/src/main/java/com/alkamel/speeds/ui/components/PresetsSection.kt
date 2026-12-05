package com.alkamel.speeds.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.SpeedPreset
import com.alkamel.speeds.model.SpeedUnit
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalAlkamelColors
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun PresetsSection(
    presets: List<SpeedPreset>,
    config: SpeedConfig,
    onSelectPreset: (SpeedPreset) -> Unit,
    onAddPresetClick: () -> Unit,
    onEditPresetClick: (SpeedPreset) -> Unit,
    onDeletePresetClick: (SpeedPreset) -> Unit,
    modifier: Modifier = Modifier
) {
    var isEditMode by remember { mutableStateOf(false) }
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
                .padding(16.dp)
        ) {
            // Section header + quick actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.label_presets_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.label_presets_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TextButton(
                        onClick = { isEditMode = !isEditMode },
                        modifier = Modifier.testTag("toggle_edit_presets_button")
                    ) {
                        Text(
                            text = if (isEditMode) {
                                stringResource(R.string.btn_done)
                            } else {
                                stringResource(R.string.btn_edit_presets)
                            }
                        )
                    }
                    FilledTonalButton(
                        onClick = onAddPresetClick,
                        modifier = Modifier.testTag("add_preset_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(text = stringResource(R.string.btn_add_preset))
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            if (presets.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.msg_presets_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    maxItemsInEachRow = 3
                ) {
                    presets.forEach { preset ->
                        val isSelected = !config.isSplitMode &&
                            config.downloadLimitKbps == preset.speedKbps

                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(MaterialTheme.shapes.medium)
                                .testTag("preset_chip_${preset.speedKbps}")
                                .combinedClickable(
                                    onClick = {
                                        if (isEditMode) {
                                            onEditPresetClick(preset)
                                        } else {
                                            onSelectPreset(preset)
                                        }
                                    },
                                    onLongClick = { onEditPresetClick(preset) }
                                ),
                            shape = MaterialTheme.shapes.medium,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            },
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) {
                                    extendedColors.activeGlow
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                }
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        imageVector = when {
                                            isSelected -> Icons.Rounded.CheckCircle
                                            preset.isUnlimited -> Icons.Rounded.AllInclusive
                                            else -> Icons.Rounded.Speed
                                        },
                                        contentDescription = null,
                                        tint = if (isSelected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = preset.label,
                                        fontFamily = if (preset.isUnlimited) {
                                            MaterialTheme.typography.labelLarge.fontFamily
                                        } else {
                                            JetBrainsMonoFontFamily
                                        },
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                        fontSize = 13.sp,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                AnimatedVisibility(visible = isEditMode) {
                                    Row(
                                        modifier = Modifier.padding(top = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconButton(
                                            onClick = { onEditPresetClick(preset) },
                                            modifier = Modifier
                                                .size(40.dp)
                                                .testTag("edit_preset_${preset.id}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Edit,
                                                contentDescription = stringResource(R.string.cd_edit_preset),
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = { onDeletePresetClick(preset) },
                                            modifier = Modifier
                                                .size(40.dp)
                                                .testTag("delete_preset_${preset.id}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteOutline,
                                                contentDescription = stringResource(R.string.cd_delete_preset),
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PresetEditorDialog(
    initialPreset: SpeedPreset?,
    onDismiss: () -> Unit,
    onSave: (speedKbps: Long, customLabel: String?) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    val isEditing = initialPreset != null
    var isUnlimited by remember(initialPreset) {
        mutableStateOf(initialPreset?.isUnlimited ?: false)
    }
    var selectedUnit by remember(initialPreset) {
        mutableStateOf(
            if (initialPreset != null && initialPreset.speedKbps >= 1024L && initialPreset.speedKbps % 1024L == 0L) {
                SpeedUnit.MBPS
            } else {
                SpeedUnit.KBPS
            }
        )
    }
    var speedInput by remember(initialPreset) {
        mutableStateOf(
            when {
                initialPreset == null -> "512"
                initialPreset.isUnlimited -> ""
                initialPreset.speedKbps >= 1024L && initialPreset.speedKbps % 1024L == 0L ->
                    (initialPreset.speedKbps / 1024L).toString()
                else -> initialPreset.speedKbps.toString()
            }
        )
    }
    var customLabel by remember(initialPreset) {
        mutableStateOf(initialPreset?.label ?: "")
    }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (isEditing) R.string.dialog_edit_preset_title else R.string.dialog_add_preset_title
                ),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.label_unlimited),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Switch(
                        checked = isUnlimited,
                        onCheckedChange = { checked ->
                            isUnlimited = checked
                            errorMessage = null
                        },
                        modifier = Modifier.testTag("preset_unlimited_switch")
                    )
                }

                AnimatedVisibility(visible = !isUnlimited) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = speedInput,
                            onValueChange = { value ->
                                speedInput = value.filter { it.isDigit() || it == '.' }
                                errorMessage = null
                            },
                            label = { Text(stringResource(R.string.label_preset_value)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError = errorMessage != null,
                            supportingText = errorMessage?.let { msg -> { Text(msg) } },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("preset_value_input")
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SpeedUnit.entries.forEach { unit ->
                                FilterChip(
                                    selected = selectedUnit == unit,
                                    onClick = { selectedUnit = unit },
                                    label = { Text(unit.label) },
                                    modifier = Modifier.testTag("preset_unit_${unit.name}")
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = customLabel,
                    onValueChange = { customLabel = it },
                    label = { Text(stringResource(R.string.label_preset_name_optional)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("preset_label_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isUnlimited) {
                        onSave(0L, customLabel.takeIf { it.isNotBlank() })
                    } else {
                        val parsed = speedInput.toDoubleOrNull()
                        if (parsed == null || parsed <= 0.0) {
                            errorMessage = "يرجى إدخال قيمة رقمية أكبر من الصفر"
                            return@Button
                        }
                        val kbps = (parsed * selectedUnit.multiplierKbps).roundToLong()
                            .coerceIn(16L, 1_024_000L)
                        onSave(kbps, customLabel.takeIf { it.isNotBlank() })
                    }
                },
                modifier = Modifier.testTag("preset_save_button")
            ) {
                Text(stringResource(R.string.btn_save))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (onDelete != null) {
                    TextButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("preset_dialog_delete_button")
                    ) {
                        Text(
                            text = stringResource(R.string.btn_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("preset_cancel_button")
                ) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        }
    )
}
