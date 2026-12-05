package com.alkamel.speeds.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.TrafficStats
import com.alkamel.speeds.model.VpnServiceState
import com.alkamel.speeds.model.formatLimitKbps
import com.alkamel.speeds.model.kbpsToBytesPerSec
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalAlkamelColors
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun HeroGaugeCard(
    serviceState: VpnServiceState,
    config: SpeedConfig,
    stats: TrafficStats,
    onTogglePower: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extendedColors = LocalAlkamelColors.current
    val isRunning = serviceState == VpnServiceState.RUNNING
    val isStarting = serviceState == VpnServiceState.STARTING

    // Compute normalized gauge utilization (0f..1f)
    val targetFraction = when {
        !isRunning -> 0f
        config.downloadLimitKbps <= 0L -> {
            // Unlimited mode: soft logarithmic fill up to 50 Mbps
            val mbps = (stats.downloadBytesPerSec * 8.0) / 1_000_000.0
            (mbps / 50.0).toFloat().coerceIn(0.15f, 1f)
        }
        else -> {
            val capBps = kbpsToBytesPerSec(config.downloadLimitKbps).coerceAtLeast(1L)
            (stats.downloadBytesPerSec.toFloat() / capBps.toFloat()).coerceIn(0.06f, 1f)
        }
    }

    val animatedSweep by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "gaugeSweep"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.20f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    val powerBgColor by animateColorAsState(
        targetValue = if (isRunning) extendedColors.activePowerBg else extendedColors.idlePowerBg,
        animationSpec = tween(250),
        label = "powerBg"
    )
    val powerContentColor by animateColorAsState(
        targetValue = if (isRunning) extendedColors.activePowerContent else extendedColors.idlePowerContent,
        animationSpec = tween(250),
        label = "powerContent"
    )

    val statusText = when (serviceState) {
        VpnServiceState.RUNNING -> stringResource(R.string.status_active)
        VpnServiceState.STARTING -> stringResource(R.string.status_connecting)
        VpnServiceState.STOPPED -> stringResource(R.string.status_inactive)
    }

    val powerActionLabel = if (isRunning) {
        stringResource(R.string.btn_stop_limiter)
    } else {
        stringResource(R.string.btn_start_limiter)
    }

    val powerButtonCd = stringResource(R.string.cd_power_button)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = if (isRunning) {
                extendedColors.activeGlow.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isRunning) 6.dp else 2.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(extendedColors.heroStart, extendedColors.heroEnd)
                    )
                )
                .padding(horizontal = 20.dp, vertical = 20.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Status badge row
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isRunning) {
                        extendedColors.activeGlow.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isRunning) {
                            extendedColors.activeGlow.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isRunning) extendedColors.uploadAccent
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                )
                        )
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isRunning) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Radial Speedometer Arc + Central Power Button
                Box(
                    modifier = Modifier.size(216.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val trackColor = extendedColors.gaugeTrack
                    val dlColor = extendedColors.downloadAccent
                    val ulColor = extendedColors.uploadAccent
                    val glowColor = extendedColors.activeGlow

                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokePx = 15.dp.toPx()
                        val padding = strokePx + 10.dp.toPx()
                        val arcSize = Size(size.width - padding * 2, size.height - padding * 2)
                        val topLeft = Offset(padding, padding)
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val outerRadius = (size.minDimension / 2f) - 4.dp.toPx()

                        // Subtle ambient glow when running
                        if (isRunning) {
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        glowColor.copy(alpha = pulseAlpha * 0.35f),
                                        glowColor.copy(alpha = 0f)
                                    ),
                                    center = center,
                                    radius = size.minDimension / 2f
                                ),
                                radius = size.minDimension / 2f,
                                center = center
                            )
                        }

                        // Decorative perimeter tick marks (150° to 390°, 240° sweep)
                        val totalTicks = 24
                        for (i in 0..totalTicks) {
                            val angleDeg = 150.0 + (240.0 * i / totalTicks)
                            val rad = Math.toRadians(angleDeg)
                            val isMajor = i % 4 == 0
                            val innerTickR = outerRadius - if (isMajor) 8.dp.toPx() else 4.dp.toPx()
                            val start = Offset(
                                center.x + (cos(rad) * innerTickR).toFloat(),
                                center.y + (sin(rad) * innerTickR).toFloat()
                            )
                            val end = Offset(
                                center.x + (cos(rad) * outerRadius).toFloat(),
                                center.y + (sin(rad) * outerRadius).toFloat()
                            )
                            val tickActive = isRunning && (i.toFloat() / totalTicks) <= animatedSweep
                            drawLine(
                                color = if (tickActive) dlColor else trackColor,
                                start = start,
                                end = end,
                                strokeWidth = if (isMajor) 2.5.dp.toPx() else 1.5.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }

                        // Background track arc
                        drawArc(
                            color = trackColor,
                            startAngle = 150f,
                            sweepAngle = 240f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )

                        // Active sweep arc
                        if (animatedSweep > 0.005f) {
                            drawArc(
                                brush = Brush.sweepGradient(
                                    colors = listOf(dlColor, glowColor, ulColor, dlColor),
                                    center = center
                                ),
                                startAngle = 150f,
                                sweepAngle = 240f * animatedSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round)
                            )
                        }
                    }

                    // Prominent central Power button (116.dp diameter)
                    Surface(
                        modifier = Modifier
                            .size(116.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = powerButtonCd }
                            .testTag("power_toggle_button")
                            .clickable(
                                enabled = !isStarting,
                                role = Role.Button,
                                onClick = onTogglePower
                            ),
                        shape = CircleShape,
                        color = powerBgColor,
                        shadowElevation = if (isRunning) 10.dp else 3.dp,
                        border = BorderStroke(
                            width = 2.dp,
                            color = if (isRunning) {
                                extendedColors.activeGlow.copy(alpha = 0.7f)
                            } else {
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            if (isStarting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(34.dp),
                                    color = powerContentColor,
                                    strokeWidth = 3.dp
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.PowerSettingsNew,
                                    contentDescription = null,
                                    tint = powerContentColor,
                                    modifier = Modifier.size(40.dp)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (isRunning) "إيقاف" else "تشغيل",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = powerContentColor
                                )
                            }
                        }
                    }
                }

                // Active Limit Pill
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.label_current_limit),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        if (config.isSplitMode) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = "↓ ${formatLimitKbps(config.downloadLimitKbps)}",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 17.sp,
                                    color = extendedColors.downloadAccent
                                )
                                Text(
                                    text = "|",
                                    color = MaterialTheme.colorScheme.outline
                                )
                                Text(
                                    text = "↑ ${formatLimitKbps(config.uploadLimitKbps)}",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 17.sp,
                                    color = extendedColors.uploadAccent
                                )
                            }
                        } else {
                            Text(
                                text = formatLimitKbps(config.downloadLimitKbps),
                                fontFamily = if (config.downloadLimitKbps > 0L) {
                                    JetBrainsMonoFontFamily
                                } else {
                                    MaterialTheme.typography.titleLarge.fontFamily
                                },
                                fontWeight = FontWeight.Bold,
                                fontSize = 22.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.testTag("active_limit_readout")
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Engine technical guarantee subtitle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "$powerActionLabel • ${stringResource(R.string.engine_strict_badge)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
