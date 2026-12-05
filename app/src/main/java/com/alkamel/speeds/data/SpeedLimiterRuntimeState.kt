package com.alkamel.speeds.data

import com.alkamel.speeds.model.TrafficStats
import com.alkamel.speeds.model.VpnServiceState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared in-process state bridge between [com.alkamel.speeds.vpn.SpeedLimiterVpnService]
 * and the Compose UI layer. Ensures zero-latency updates for live speeds and counters.
 */
object SpeedLimiterRuntimeState {

    private val _serviceState = MutableStateFlow(VpnServiceState.STOPPED)
    val serviceState: StateFlow<VpnServiceState> = _serviceState.asStateFlow()

    private val _trafficStats = MutableStateFlow(TrafficStats())
    val trafficStats: StateFlow<TrafficStats> = _trafficStats.asStateFlow()

    private val downloadBytesCounter = AtomicLong(0L)
    private val uploadBytesCounter = AtomicLong(0L)
    private val lastTickDownloadBytes = AtomicLong(0L)
    private val lastTickUploadBytes = AtomicLong(0L)
    private val sessionStartMs = AtomicLong(0L)

    fun setServiceState(state: VpnServiceState) {
        if (state == VpnServiceState.RUNNING && sessionStartMs.get() == 0L) {
            sessionStartMs.set(System.currentTimeMillis())
        } else if (state == VpnServiceState.STOPPED) {
            sessionStartMs.set(0L)
            _trafficStats.value = _trafficStats.value.copy(
                downloadBytesPerSec = 0L,
                uploadBytesPerSec = 0L,
                activeTcpSessions = 0,
                activeUdpSessions = 0
            )
        }
        _serviceState.value = state
    }

    fun recordDownload(bytes: Int) {
        if (bytes > 0) {
            downloadBytesCounter.addAndGet(bytes.toLong())
        }
    }

    fun recordUpload(bytes: Int) {
        if (bytes > 0) {
            uploadBytesCounter.addAndGet(bytes.toLong())
        }
    }

    fun resetSessionCounters() {
        downloadBytesCounter.set(0L)
        uploadBytesCounter.set(0L)
        lastTickDownloadBytes.set(0L)
        lastTickUploadBytes.set(0L)
        if (_serviceState.value == VpnServiceState.RUNNING) {
            sessionStartMs.set(System.currentTimeMillis())
        }
        _trafficStats.value = TrafficStats(
            activeTcpSessions = _trafficStats.value.activeTcpSessions,
            activeUdpSessions = _trafficStats.value.activeUdpSessions
        )
    }

    /**
     * Called once per second by the VPN service telemetry ticker.
     */
    fun publishTick(intervalMillis: Long, activeTcp: Int, activeUdp: Int): TrafficStats {
        val currentDl = downloadBytesCounter.get()
        val currentUl = uploadBytesCounter.get()
        val prevDl = lastTickDownloadBytes.getAndSet(currentDl)
        val prevUl = lastTickUploadBytes.getAndSet(currentUl)

        val elapsedSec = (intervalMillis.coerceAtLeast(100L)).toDouble() / 1000.0
        val dlRate = ((currentDl - prevDl).coerceAtLeast(0L) / elapsedSec).toLong()
        val ulRate = ((currentUl - prevUl).coerceAtLeast(0L) / elapsedSec).toLong()

        val start = sessionStartMs.get()
        val durationSec = if (start > 0L) {
            ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }

        val stats = TrafficStats(
            downloadBytesPerSec = dlRate,
            uploadBytesPerSec = ulRate,
            totalDownloadBytes = currentDl,
            totalUploadBytes = currentUl,
            sessionDurationSeconds = durationSec,
            activeTcpSessions = activeTcp,
            activeUdpSessions = activeUdp
        )
        _trafficStats.value = stats
        return stats
    }
}
