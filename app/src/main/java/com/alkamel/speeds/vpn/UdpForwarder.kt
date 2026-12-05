package com.alkamel.speeds.vpn

import android.net.VpnService
import android.util.Log
import com.alkamel.speeds.data.SpeedLimiterRuntimeState
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class FlowKey(
    val clientIp: Int,
    val clientPort: Int,
    val remoteIp: Int,
    val remotePort: Int
)

/**
 * Proxies IPv4 UDP packets through protected [DatagramChannel]s with strict
 * upload and download Token Bucket enforcement.
 */
class UdpForwarder(
    private val vpnService: VpnService,
    private val downloadBucket: StrictTokenBucket,
    private val uploadBucket: StrictTokenBucket,
    private val writeToTun: (ByteArray) -> Unit
) {
    private class UdpSession(
        val key: FlowKey,
        val channel: DatagramChannel,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private val sessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val running = AtomicBoolean(false)
    private val packetIdGen = AtomicInteger(1)
    private val selectorLock = Any()

    private var selector: Selector? = null
    private var readerThread: Thread? = null
    private val sendExecutor: ExecutorService = Executors.newFixedThreadPool(2)

    val activeSessionCount: Int
        get() = sessions.size

    fun start() {
        if (!running.compareAndSet(false, true)) return
        selector = Selector.open()
        readerThread = Thread({ runSelectorLoop() }, "AlkamelUdpReader").apply {
            isDaemon = true
            start()
        }
    }

    fun handleOutboundUdp(ipHeader: Ipv4Header, udp: UdpDatagram) {
        if (!running.get()) return
        val key = FlowKey(
            clientIp = ipHeader.sourceIp,
            clientPort = udp.sourcePort,
            remoteIp = ipHeader.destinationIp,
            remotePort = udp.destinationPort
        )
        val payload = udp.payload
        val totalSize = ipHeader.totalLength

        sendExecutor.execute {
            if (!running.get()) return@execute
            try {
                val session = getOrCreateSession(key, ipHeader) ?: return@execute
                session.lastActiveMs = System.currentTimeMillis()

                // Strictly enforce upload cap BEFORE transmitting upstream
                if (!uploadBucket.acquire(totalSize)) return@execute

                val buffer = ByteBuffer.wrap(payload)
                session.channel.write(buffer)
                SpeedLimiterRuntimeState.recordUpload(totalSize)
            } catch (e: IOException) {
                closeSession(key)
            } catch (e: Exception) {
                Log.w(TAG, "UDP send error: ${e.message}")
            }
        }
    }

    private fun getOrCreateSession(key: FlowKey, ipHeader: Ipv4Header): UdpSession? {
        sessions[key]?.let { return it }

        if (sessions.size >= MAX_UDP_SESSIONS) {
            sweepIdleSessions(forceAggressive = true)
        }

        val channel = DatagramChannel.open()
        return try {
            if (!vpnService.protect(channel.socket())) {
                channel.close()
                return null
            }
            channel.configureBlocking(false)
            channel.connect(InetSocketAddress(ipHeader.destinationInetAddress(), key.remotePort))

            val session = UdpSession(key, channel)
            val existing = sessions.putIfAbsent(key, session)
            if (existing != null) {
                channel.close()
                return existing
            }

            synchronized(selectorLock) {
                val sel = selector
                if (sel != null && sel.isOpen && running.get()) {
                    sel.wakeup()
                    channel.register(sel, SelectionKey.OP_READ, session)
                }
            }
            session
        } catch (e: Exception) {
            runCatching { channel.close() }
            null
        }
    }

    private fun runSelectorLoop() {
        val readBuffer = ByteBuffer.allocate(MAX_UDP_READ_SIZE)
        var lastSweepMs = System.currentTimeMillis()

        while (running.get()) {
            try {
                val sel = selector ?: break
                val readyCount = sel.select(500L)

                if (readyCount > 0) {
                    val iterator = sel.selectedKeys().iterator()
                    while (iterator.hasNext()) {
                        val selectionKey = iterator.next()
                        iterator.remove()

                        if (!selectionKey.isValid || !selectionKey.isReadable) continue
                        val session = selectionKey.attachment() as? UdpSession ?: continue

                        readBuffer.clear()
                        val bytesRead = try {
                            session.channel.read(readBuffer)
                        } catch (_: IOException) {
                            closeSession(session.key)
                            -1
                        }

                        if (bytesRead > 0) {
                            session.lastActiveMs = System.currentTimeMillis()
                            val payload = ByteArray(bytesRead)
                            readBuffer.flip()
                            readBuffer.get(payload)

                            val totalPacketBytes = 28 + bytesRead // IPv4(20) + UDP(8) + payload
                            if (!downloadBucket.acquire(totalPacketBytes)) {
                                break
                            }

                            val responsePacket = Ipv4PacketCodec.buildUdpPacket(
                                sourceIp = session.key.remoteIp,
                                destinationIp = session.key.clientIp,
                                sourcePort = session.key.remotePort,
                                destinationPort = session.key.clientPort,
                                payload = payload,
                                payloadLength = bytesRead,
                                identification = packetIdGen.getAndIncrement()
                            )
                            writeToTun(responsePacket)
                            SpeedLimiterRuntimeState.recordDownload(responsePacket.size)
                        }
                    }
                }

                // Register lock sync point so register() never blocks indefinitely on select()
                synchronized(selectorLock) { /* barrier */ }

                val now = System.currentTimeMillis()
                if (now - lastSweepMs > SWEEP_INTERVAL_MS) {
                    sweepIdleSessions(forceAggressive = false)
                    lastSweepMs = now
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "UDP selector loop error: ${e.message}")
                }
            }
        }
    }

    fun resetAllSessions() {
        sessions.keys.toList().forEach { closeSession(it) }
    }

    private fun closeSession(key: FlowKey) {
        val removed = sessions.remove(key) ?: return
        runCatching { removed.channel.close() }
    }

    private fun sweepIdleSessions(forceAggressive: Boolean) {
        val now = System.currentTimeMillis()
        val timeout = if (forceAggressive) 10_000L else SESSION_IDLE_TIMEOUT_MS
        sessions.values.forEach { session ->
            if (now - session.lastActiveMs > timeout) {
                closeSession(session.key)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        resetAllSessions()
        runCatching { selector?.wakeup() }
        runCatching { selector?.close() }
        selector = null
        readerThread?.interrupt()
        readerThread = null
        sendExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "AlkamelUdpForwarder"
        private const val MAX_UDP_READ_SIZE = 1472
        private const val MAX_UDP_SESSIONS = 256
        private const val SESSION_IDLE_TIMEOUT_MS = 45_000L
        private const val SWEEP_INTERVAL_MS = 15_000L
    }
}
