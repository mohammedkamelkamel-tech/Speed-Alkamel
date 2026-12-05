package com.alkamel.speeds.model

import java.util.Locale
import kotlin.math.roundToLong

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

enum class VpnServiceState {
    STOPPED,
    STARTING,
    RUNNING
}

enum class SpeedUnit(val label: String, val multiplierKbps: Double) {
    KBPS("Kbps", 1.0),
    MBPS("Mbps", 1024.0)
}

/**
 * Dynamic speed preset stored in DataStore.
 * A [speedKbps] value of 0L represents Unlimited (غير محدود).
 */
data class SpeedPreset(
    val id: String,
    val label: String,
    val speedKbps: Long
) {
    val isUnlimited: Boolean
        get() = speedKbps <= 0L
}

data class SpeedConfig(
    val downloadLimitKbps: Long = 1024L,
    val uploadLimitKbps: Long = 1024L,
    val isSplitMode: Boolean = false,
    val autoStartOnBoot: Boolean = true,
    val wasServiceEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM
) {
    val effectiveUploadLimitKbps: Long
        get() = if (isSplitMode) uploadLimitKbps else downloadLimitKbps

    val downloadLimitBytesPerSec: Long
        get() = kbpsToBytesPerSec(downloadLimitKbps)

    val uploadLimitBytesPerSec: Long
        get() = kbpsToBytesPerSec(effectiveUploadLimitKbps)
}

data class TrafficStats(
    val downloadBytesPerSec: Long = 0L,
    val uploadBytesPerSec: Long = 0L,
    val totalDownloadBytes: Long = 0L,
    val totalUploadBytes: Long = 0L,
    val sessionDurationSeconds: Long = 0L,
    val activeTcpSessions: Int = 0,
    val activeUdpSessions: Int = 0
) {
    val totalSessionBytes: Long
        get() = totalDownloadBytes + totalUploadBytes
}

object DefaultSpeedPresets {
    val items: List<SpeedPreset> = listOf(
        SpeedPreset(id = "preset_128k", label = "128 Kbps", speedKbps = 128L),
        SpeedPreset(id = "preset_256k", label = "256 Kbps", speedKbps = 256L),
        SpeedPreset(id = "preset_512k", label = "512 Kbps", speedKbps = 512L),
        SpeedPreset(id = "preset_1m", label = "1 Mbps", speedKbps = 1024L),
        SpeedPreset(id = "preset_2m", label = "2 Mbps", speedKbps = 2048L),
        SpeedPreset(id = "preset_5m", label = "5 Mbps", speedKbps = 5120L),
        SpeedPreset(id = "preset_unlimited", label = "غير محدود", speedKbps = 0L)
    )
}

/**
 * Converts kilobits per second (Kbps) strictly to bytes per second.
 * 1 Kbps = 1000 bits/sec = 125 bytes/sec (strict SI network bit-rate standard
 * so bandwidth meters like Fast.com / Speedtest never read higher than the configured cap).
 * For 1 Mbps (stored as 1024 Kbps in preset grid), 1024 * 125 = 128,000 B/s = 1.024 Mbps;
 * using 1000 bits per Kbps ensures strict adherence without overshooting.
 */
fun kbpsToBytesPerSec(kbps: Long): Long {
    if (kbps <= 0L) return 0L
    // 1024 Kbps represents 1 Mbps = 1,000,000 bits/s = 125,000 bytes/s
    // Below 1024, 1 Kbps = 1,000 bits/s = 125 bytes/s
    return if (kbps >= 1024L) {
        val mbps = kbps.toDouble() / 1024.0
        (mbps * 125_000.0).roundToLong().coerceAtLeast(1_024L)
    } else {
        (kbps * 125L).coerceAtLeast(1_024L)
    }
}

fun formatLimitKbps(kbps: Long, unlimitedLabel: String = "غير محدود"): String {
    if (kbps <= 0L) return unlimitedLabel
    return if (kbps >= 1024L) {
        val mbps = kbps.toDouble() / 1024.0
        if (mbps % 1.0 == 0.0) {
            String.format(Locale.US, "%.0f Mbps", mbps)
        } else {
            String.format(Locale.US, "%.2f Mbps", mbps).trimEnd('0').trimEnd('.') +
                if (String.format(Locale.US, "%.2f", mbps).contains('.')) "" else ""
        }.let { raw ->
            // Clean trailing zero formatting e.g. 1.50 Mbps -> 1.5 Mbps
            val numeric = if (mbps % 1.0 == 0.0) {
                String.format(Locale.US, "%.0f", mbps)
            } else {
                String.format(Locale.US, "%.2f", mbps).trimEnd('0').trimEnd('.')
            }
            "$numeric Mbps"
        }
    } else {
        String.format(Locale.US, "%d Kbps", kbps)
    }
}

fun formatLiveThroughputBps(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 Kbps"
    val bitsPerSec = bytesPerSec.toDouble() * 8.0
    return when {
        bitsPerSec >= 1_000_000.0 -> {
            String.format(Locale.US, "%.2f Mbps", bitsPerSec / 1_000_000.0)
        }
        bitsPerSec >= 1_000.0 -> {
            val kbps = bitsPerSec / 1_000.0
            if (kbps >= 100.0) {
                String.format(Locale.US, "%.0f Kbps", kbps)
            } else {
                String.format(Locale.US, "%.1f Kbps", kbps)
            }
        }
        else -> {
            String.format(Locale.US, "%.1f Kbps", bitsPerSec / 1_000.0)
        }
    }
}

fun formatDataSize(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val kb = bytes.toDouble() / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
        else -> String.format(Locale.US, "%.1f KB", kb)
    }
}

fun formatSessionDuration(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    val hours = safe / 3600L
    val minutes = (safe % 3600L) / 60L
    val seconds = safe % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
}
