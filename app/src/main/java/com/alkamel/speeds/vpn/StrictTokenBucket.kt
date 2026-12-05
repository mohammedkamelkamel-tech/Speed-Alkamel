package com.alkamel.speeds.vpn

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max

/**
 * Strict, non-dropping Token Bucket / GCRA rate limiter.
 *
 * Guarantees:
 * - Never drops TCP/UDP packets: instead delays transmission smoothly in short millisecond
 *   slices so connections remain stable without ERR_CONNECTION_ABORTED.
 * - Zero initial burst (cold start = 0 pre-filled tokens), preventing speed spikes on page load
 *   or download start.
 * - Instant dynamic limit updates: calling [updateLimitBytesPerSec] wakes waiting I/O threads
 *   immediately without tearing down connections or dropping bytes.
 */
class StrictTokenBucket(
    initialLimitBytesPerSec: Long = 0L,
    private val nanoTimeProvider: () -> Long = System::nanoTime
) {
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()

    @Volatile
    private var limitBytesPerSec: Long = initialLimitBytesPerSec.coerceAtLeast(0L)

    @Volatile
    private var stopped: Boolean = false

    private var nextAvailableNanos: Long = nanoTimeProvider()
    private var generation: Long = 0L

    fun currentLimitBytesPerSec(): Long = limitBytesPerSec

    fun updateLimitBytesPerSec(newLimitBytesPerSec: Long) {
        val safe = newLimitBytesPerSec.coerceAtLeast(0L)
        lock.withLock {
            if (limitBytesPerSec == safe) return
            limitBytesPerSec = safe
            nextAvailableNanos = nanoTimeProvider()
            generation++
            condition.signalAll()
        }
    }

    fun reset() {
        lock.withLock {
            stopped = false
            nextAvailableNanos = nanoTimeProvider()
            generation++
            condition.signalAll()
        }
    }

    fun stop() {
        lock.withLock {
            stopped = true
            generation++
            condition.signalAll()
        }
    }

    /**
     * Paces transmission of [bytes] strictly under [limitBytesPerSec] using millisecond-granular
     * waiting. Never drops packets; only returns false when [stop] is invoked or the thread
     * is interrupted during service shutdown.
     */
    fun acquire(bytes: Int): Boolean {
        if (bytes <= 0) return !stopped
        if (limitBytesPerSec <= 0L) return !stopped

        var targetReleaseNanos: Long
        var reservedGeneration: Long

        lock.withLock {
            if (stopped) return false
            val activeRate = limitBytesPerSec
            if (activeRate <= 0L) return true

            val now = nanoTimeProvider()
            val durationNanos = ceil((bytes.toDouble() * 1_000_000_000.0) / activeRate.toDouble())
                .toLong()
                .coerceAtLeast(1L)

            // Zero-burst baseline: never carry over idle tokens from the past
            val startNanos = max(now, nextAvailableNanos)
            targetReleaseNanos = startNanos + durationNanos
            nextAvailableNanos = targetReleaseNanos
            reservedGeneration = generation
        }

        lock.withLock {
            while (!stopped && generation == reservedGeneration) {
                val remaining = targetReleaseNanos - nanoTimeProvider()
                if (remaining <= 0L) break
                // Sleep in bounded slices (max 50ms) to remain responsive without busy-waiting
                val waitSlice = remaining.coerceAtMost(MAX_WAIT_SLICE_NANOS)
                try {
                    condition.awaitNanos(waitSlice)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !stopped
        }
    }

    /**
     * Returns an optimal TCP payload read chunk size tailored to the current speed cap.
     * Small chunks at low speeds ensure smooth, steady streaming without burst spikes.
     */
    fun recommendedChunkSize(): Int {
        val rate = limitBytesPerSec
        if (rate <= 0L) return MAX_TCP_PAYLOAD
        val thirtyFiveMsBytes = (rate * 35L / 1000L).toInt()
        return thirtyFiveMsBytes.coerceIn(MIN_TCP_CHUNK, MAX_TCP_PAYLOAD)
    }

    /**
     * Returns a TCP Receive Window (rwnd) size proportional to the speed cap so remote
     * servers pace smoothly without overflowing local buffers.
     */
    fun recommendedTcpWindowSize(): Int {
        val rate = limitBytesPerSec
        if (rate <= 0L) return 65_535
        return when {
            rate <= 20_000L -> 4_096      // <= ~160 Kbps
            rate <= 40_000L -> 8_192      // <= ~320 Kbps
            rate <= 80_000L -> 12_288     // <= ~640 Kbps
            rate <= 200_000L -> 24_576    // <= ~1.6 Mbps
            rate <= 500_000L -> 40_960    // <= ~4 Mbps
            else -> 65_535
        }
    }

    companion object {
        const val MIN_TCP_CHUNK = 512
        const val MAX_TCP_PAYLOAD = 1360
        private const val MAX_WAIT_SLICE_NANOS = 50_000_000L // 50ms
    }
}
