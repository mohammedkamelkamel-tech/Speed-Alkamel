package com.alkamel.speeds

import com.alkamel.speeds.model.DefaultSpeedPresets
import com.alkamel.speeds.model.formatDataSize
import com.alkamel.speeds.model.formatLimitKbps
import com.alkamel.speeds.model.kbpsToBytesPerSec
import com.alkamel.speeds.vpn.IpProtocols
import com.alkamel.speeds.vpn.Ipv4PacketCodec
import com.alkamel.speeds.vpn.StrictTokenBucket
import com.alkamel.speeds.vpn.TcpFlags
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SpeedLimiterEngineTest {

    @Test
    fun `strict token bucket never overshoots rate even from cold start`() {
        // 64,000 bytes/sec = 512 Kbps -> 16,000 bytes must take at least ~250ms
        val bucket = StrictTokenBucket(initialLimitBytesPerSec = 64_000L)
        val startNanos = System.nanoTime()

        repeat(20) {
            assertTrue(bucket.acquire(800))
        }

        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        // 16,000 bytes / 64,000 B/s = 250ms strictly enforced with zero initial burst
        assertTrue("Expected >= 235ms, actual=${elapsedMs}ms", elapsedMs >= 235L)
    }

    @Test
    fun `unlimited bucket returns immediately`() {
        val bucket = StrictTokenBucket(initialLimitBytesPerSec = 0L)
        val startNanos = System.nanoTime()
        repeat(100) {
            assertTrue(bucket.acquire(1400))
        }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Unlimited mode should not sleep, took ${elapsedMs}ms", elapsedMs < 50L)
    }

    @Test
    fun `dynamic limit update wakes waiting thread immediately`() {
        // Very slow rate: 1000 B/s -> acquiring 5000 bytes would sleep 5 seconds
        val bucket = StrictTokenBucket(initialLimitBytesPerSec = 1_000L)
        val finished = CountDownLatch(1)
        val startNanos = System.nanoTime()

        thread {
            bucket.acquire(5_000)
            finished.countDown()
        }

        Thread.sleep(60L)
        // Switch instantaneously to Unlimited
        bucket.updateLimitBytesPerSec(0L)

        assertTrue("Waiting thread should wake immediately on rate change", finished.await(300L, TimeUnit.MILLISECONDS))
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Should wake well before 5s, took ${elapsedMs}ms", elapsedMs < 400L)
    }

    @Test
    fun `ipv4 tcp packet roundtrip preserves headers payload and checksum`() {
        val srcIp = (10 shl 24) or (10 shl 16) or 2
        val dstIp = (1 shl 24) or (1 shl 16) or (1 shl 8) or 1
        val payload = "Alkamel-Speeds-TCP".toByteArray()

        val raw = Ipv4PacketCodec.buildTcpPacket(
            sourceIp = srcIp,
            destinationIp = dstIp,
            sourcePort = 443,
            destinationPort = 52345,
            sequenceNumber = 123456L,
            acknowledgementNumber = 789012L,
            flags = TcpFlags.PSH or TcpFlags.ACK,
            windowSize = 8192,
            payload = payload
        )

        val ip = Ipv4PacketCodec.parseIpv4Header(raw, raw.size)
        assertNotNull(ip)
        assertEquals(IpProtocols.TCP, ip!!.protocol)
        assertEquals(srcIp, ip.sourceIp)
        assertEquals(dstIp, ip.destinationIp)
        assertEquals(0, Ipv4PacketCodec.computeChecksum(raw, 0, ip.headerLength))
        assertEquals(
            0,
            Ipv4PacketCodec.computeTransportChecksum(
                sourceIp = srcIp,
                destinationIp = dstIp,
                protocol = IpProtocols.TCP,
                packet = raw,
                transportOffset = ip.headerLength,
                transportLength = raw.size - ip.headerLength
            )
        )

        val tcp = Ipv4PacketCodec.parseTcp(raw, ip)
        assertNotNull(tcp)
        assertEquals(443, tcp!!.sourcePort)
        assertEquals(52345, tcp.destinationPort)
        assertEquals(123456L, tcp.sequenceNumber)
        assertEquals(789012L, tcp.acknowledgementNumber)
        assertTrue(tcp.isPsh && tcp.isAck)
        assertArrayEquals(payload, tcp.payload)
    }

    @Test
    fun `ipv4 udp packet roundtrip preserves ports and payload`() {
        val srcIp = (8 shl 24) or (8 shl 16) or (8 shl 8) or 8
        val dstIp = (10 shl 24) or (10 shl 16) or 2
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

        val raw = Ipv4PacketCodec.buildUdpPacket(
            sourceIp = srcIp,
            destinationIp = dstIp,
            sourcePort = 53,
            destinationPort = 49152,
            payload = payload
        )

        val ip = Ipv4PacketCodec.parseIpv4Header(raw, raw.size)
        assertNotNull(ip)
        assertEquals(IpProtocols.UDP, ip!!.protocol)
        val udp = Ipv4PacketCodec.parseUdp(raw, ip)
        assertNotNull(udp)
        assertEquals(53, udp!!.sourcePort)
        assertEquals(49152, udp.destinationPort)
        assertArrayEquals(payload, udp.payload)
    }

    @Test
    fun `default presets and unit conversions match specification`() {
        assertEquals(7, DefaultSpeedPresets.items.size)
        assertEquals(16_000L, kbpsToBytesPerSec(128L))
        assertEquals(125_000L, kbpsToBytesPerSec(1024L))
        assertEquals(0L, kbpsToBytesPerSec(0L))
        assertEquals("128 Kbps", formatLimitKbps(128L))
        assertEquals("1 Mbps", formatLimitKbps(1024L))
        assertEquals("5 Mbps", formatLimitKbps(5120L))
        assertEquals("غير محدود", formatLimitKbps(0L))
        assertEquals("1.50 MB", formatDataSize(1_572_864L))
    }
}
