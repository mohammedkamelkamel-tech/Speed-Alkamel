package com.alkamel.speeds.vpn

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max

/**
 * Strict, zero-overshoot Token Bucket / GCRA rate limiter.
 *
 * Key guarantees:
 * 1. Cold-start zero burst: starts with 0 pre-filled tokens so initial TCP/UDP bursts
 *    on page loads or download starts never exceed the configured cap.
 * 2. Strict reservation pacing: concurrent flows reserve sequential time slots at the exact
 *    byte rate without holding the lock during sleep, ensuring total aggregate throughput
 *    never exceeds [limitBytesPerSec].
 * 3. Instant dynamic reconfiguration: calling [updateLimitBytesPerSec] immediately wakes
 *    all waiting threads so preset/slider changes take effect with zero reconnect.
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
            // Reset pacing cursor to now with ZERO burst credit so lowering speed takes effect immediately
            // and raising speed releases any waiting transfers right away.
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
     * Blocks the calling I/O thread strictly until [bytes] are permitted to be transmitted
     * under the current rate ceiling. Returns false if the bucket was stopped or interrupted.
     */
    fun acquire(bytes: Int): Boolean {
        if (bytes <= 0) return !stopped
        val currentLimit = limitBytesPerSec
        if (currentLimit <= 0L) return !stopped // Unlimited mode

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

            // Strict zero-burst baseline: never pull tokens from the past (no idle burst hoarding).
            val startNanos = max(now, nextAvailableNanos)
            targetReleaseNanos = startNanos + durationNanos
            nextAvailableNanos = targetReleaseNanos
            reservedGeneration = generation
        }

        // Wait until targetReleaseNanos (strictly BEFORE emitting the bytes so even t=0 has 0 overshoot).
        lock.withLock {
            while (!stopped && generation == reservedGeneration) {
                val remaining = targetReleaseNanos - nanoTimeProvider()
                if (remaining <= 0L) break
                try {
                    condition.awaitNanos(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !stopped
        }
    }

    /**
     * Returns an optimal TCP payload read chunk size tailored to the current speed limit.
     * Smaller chunks at low speeds (e.g. 128 Kbps) prevent chunky stalls and keep the
     * rolling throughput flat and strictly under the cap.
     */
    fun recommendedChunkSize(): Int {
        val rate = limitBytesPerSec
        if (rate <= 0L) return MAX_TCP_PAYLOAD
        // Target ~35ms worth of data per chunk, clamped between 400 and 1360 bytes.
        val thirtyFiveMsBytes = (rate * 35L / 1000L).toInt()
        return thirtyFiveMsBytes.coerceIn(MIN_TCP_CHUNK, MAX_TCP_PAYLOAD)
    }

    /**
     * Returns a TCP Receive Window (rwnd) size proportional to the speed cap so remote servers
     * naturally throttle congestion window growth instead of flooding local socket buffers.
     */
    fun recommendedTcpWindowSize(): Int {
        val rate = limitBytesPerSec
        if (rate <= 0L) return 65_535
        return when {
            rate <= 20_000L -> 4_096      // <= ~160 Kbps
            rate <= 40_000L -> 6_144      // <= ~320 Kbps
            rate <= 80_000L -> 8_192      // <= ~640 Kbps
            rate <= 200_000L -> 16_384    // <= ~1.6 Mbps
            rate <= 500_000L -> 32_768    // <= ~4 Mbps
            else -> 65_535
        }
    }

    companion object {
        const val MIN_TCP_CHUNK = 400
        const val MAX_TCP_PAYLOAD = 1360
    }
}
