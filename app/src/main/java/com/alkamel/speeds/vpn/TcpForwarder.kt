package com.alkamel.speeds.vpn

import android.net.VpnService
import android.util.Log
import com.alkamel.speeds.data.SpeedLimiterRuntimeState
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Full user-space IPv4 TCP proxy over Android [VpnService].
 *
 * Each TCP flow is terminated cleanly against the TUN device and bridged to a protected
 * upstream [SocketChannel] (`vpnService.protect(socket)`).
 *
 * Strict no-overshoot mechanisms:
 * - Outbound (upload) payloads are paced via [uploadBucket] before writing upstream.
 * - Inbound (download) reads use dynamic small chunks (`downloadBucket.recommendedChunkSize()`)
 *   and are strictly paced via [downloadBucket] BEFORE writing packets to the TUN interface.
 * - Advertised TCP Receive Window (`rwnd`) scales dynamically with the speed cap to avoid
 *   remote server burst flooding and kernel socket bufferbloat.
 */
class TcpForwarder(
    private val vpnService: VpnService,
    private val downloadBucket: StrictTokenBucket,
    private val uploadBucket: StrictTokenBucket,
    private val writeToTun: (ByteArray) -> Unit
) {
    private enum class State {
        CONNECTING,
        ESTABLISHED,
        CLOSING,
        CLOSED
    }

    private inner class TcpSession(
        val key: FlowKey,
        val channel: SocketChannel,
        initialClientSeq: Long
    ) {
        val stateLock = Any()

        @Volatile
        var state: State = State.CONNECTING

        var serverSeq: Long = Random.nextLong(100_000L, 1_000_000_000L)
        var clientNextSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL

        @Volatile
        var clientWindow: Int = 32_768

        @Volatile
        var lastActiveMs: Long = System.currentTimeMillis()
    }

    private val sessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val running = AtomicBoolean(false)
    private val packetIdGen = AtomicInteger(1)

    private val ioPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "AlkamelTcpIo").apply { isDaemon = true }
    }
    private val sweeper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AlkamelTcpSweeper").apply { isDaemon = true }
    }

    val activeSessionCount: Int
        get() = sessions.size

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sweeper.scheduleWithFixedDelay(
            { sweepIdleSessions() },
            20L,
            20L,
            TimeUnit.SECONDS
        )
    }

    fun handleOutboundTcp(ipHeader: Ipv4Header, tcp: TcpSegment) {
        if (!running.get()) return

        val key = FlowKey(
            clientIp = ipHeader.sourceIp,
            clientPort = tcp.sourcePort,
            remoteIp = ipHeader.destinationIp,
            remotePort = tcp.destinationPort
        )

        if (tcp.isRst) {
            closeSession(key, sendRstToClient = false)
            return
        }

        if (tcp.isSyn && !tcp.isAck) {
            handleSyn(key, ipHeader, tcp)
            return
        }

        val session = sessions[key]
        if (session == null) {
            // Unknown flow: send RST so client immediately recovers
            sendTcpControl(
                key = key,
                seq = tcp.acknowledgementNumber,
                ack = (tcp.sequenceNumber + tcp.payload.size.toLong() + if (tcp.isFin) 1L else 0L) and 0xFFFFFFFFL,
                flags = TcpFlags.RST or TcpFlags.ACK,
                window = 0
            )
            return
        }

        session.lastActiveMs = System.currentTimeMillis()
        if (tcp.windowSize > 0) {
            session.clientWindow = tcp.windowSize
        }

        if (tcp.payload.isNotEmpty()) {
            handleClientPayload(session, ipHeader, tcp)
        }

        if (tcp.isFin) {
            handleClientFin(session, tcp)
        }
    }

    private fun handleSyn(key: FlowKey, ipHeader: Ipv4Header, tcp: TcpSegment) {
        // Close any stale session with same 4-tuple
        sessions[key]?.let { existing ->
            if (existing.state == State.CONNECTING) {
                // Retransmitted SYN while connecting; ignore safely
                return
            }
            closeSession(key, sendRstToClient = false)
        }

        if (sessions.size >= MAX_TCP_SESSIONS) {
            sweepIdleSessions(aggressive = true)
        }

        val channel = try {
            SocketChannel.open()
        } catch (_: IOException) {
            return
        }

        val session = TcpSession(key, channel, tcp.sequenceNumber)
        sessions[key] = session

        ioPool.execute {
            if (!running.get() || session.state == State.CLOSED) {
                closeSession(key, sendRstToClient = false)
                return@execute
            }
            try {
                channel.configureBlocking(true)
                val socket = channel.socket()
                socket.tcpNoDelay = true
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS
                socket.receiveBufferSize = downloadBucket.recommendedTcpWindowSize().coerceIn(4_096, 65_536)

                if (!vpnService.protect(socket)) {
                    closeSession(key, sendRstToClient = true)
                    return@execute
                }

                socket.connect(
                    InetSocketAddress(ipHeader.destinationInetAddress(), key.remotePort),
                    CONNECT_TIMEOUT_MS
                )

                val synAckSeq: Long
                val synAckAck: Long
                synchronized(session.stateLock) {
                    if (session.state != State.CONNECTING || !running.get()) {
                        closeSession(key, sendRstToClient = false)
                        return@execute
                    }
                    synAckSeq = session.serverSeq
                    synAckAck = session.clientNextSeq
                    session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                    session.state = State.ESTABLISHED
                }

                // Send SYN-ACK back to TUN
                sendTcpControl(
                    key = key,
                    seq = synAckSeq,
                    ack = synAckAck,
                    flags = TcpFlags.SYN or TcpFlags.ACK,
                    window = uploadBucket.recommendedTcpWindowSize()
                )

                // Start downstream reading loop on this I/O worker thread
                runDownstreamReader(session)
            } catch (e: IOException) {
                closeSession(key, sendRstToClient = true)
            } catch (e: Exception) {
                Log.w(TAG, "TCP session error: ${e.message}")
                closeSession(key, sendRstToClient = true)
            }
        }
    }

    private fun handleClientPayload(session: TcpSession, ipHeader: Ipv4Header, tcp: TcpSegment) {
        val payload = tcp.payload
        val packetBytes = ipHeader.totalLength

        val shouldForward: Boolean
        val ackToSend: Long
        val seqToUse: Long

        synchronized(session.stateLock) {
            if (session.state != State.ESTABLISHED) return
            if (tcp.sequenceNumber == session.clientNextSeq) {
                session.clientNextSeq = (session.clientNextSeq + payload.size.toLong()) and 0xFFFFFFFFL
                shouldForward = true
            } else {
                // Duplicate or out-of-order segment: re-ACK expected sequence number
                shouldForward = false
            }
            ackToSend = session.clientNextSeq
            seqToUse = session.serverSeq
        }

        if (!shouldForward) {
            sendTcpControl(
                key = session.key,
                seq = seqToUse,
                ack = ackToSend,
                flags = TcpFlags.ACK,
                window = uploadBucket.recommendedTcpWindowSize()
            )
            return
        }

        ioPool.execute {
            if (!running.get() || session.state == State.CLOSED) return@execute
            try {
                // Strictly enforce upload rate limit BEFORE forwarding to remote server
                if (!uploadBucket.acquire(packetBytes)) return@execute

                val buf = ByteBuffer.wrap(payload)
                synchronized(session.channel) {
                    while (buf.hasRemaining() && session.state == State.ESTABLISHED) {
                        session.channel.write(buf)
                    }
                }
                SpeedLimiterRuntimeState.recordUpload(packetBytes)
                session.lastActiveMs = System.currentTimeMillis()

                val currentSeq: Long
                val currentAck: Long
                synchronized(session.stateLock) {
                    currentSeq = session.serverSeq
                    currentAck = session.clientNextSeq
                }

                // Acknowledge receipt with dynamic receive window reflecting current upload limit
                sendTcpControl(
                    key = session.key,
                    seq = currentSeq,
                    ack = currentAck,
                    flags = TcpFlags.ACK,
                    window = uploadBucket.recommendedTcpWindowSize()
                )
            } catch (_: IOException) {
                closeSession(session.key, sendRstToClient = true)
            }
        }
    }

    private fun handleClientFin(session: TcpSession, tcp: TcpSegment) {
        val seqToSend: Long
        val ackToSend: Long
        synchronized(session.stateLock) {
            if (session.state == State.CLOSED) return
            val finEndSeq = (tcp.sequenceNumber + tcp.payload.size.toLong() + 1L) and 0xFFFFFFFFL
            if (finEndSeq != session.clientNextSeq) {
                session.clientNextSeq = finEndSeq
            }
            seqToSend = session.serverSeq
            ackToSend = session.clientNextSeq
            session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
            session.state = State.CLOSING
        }

        sendTcpControl(
            key = session.key,
            seq = seqToSend,
            ack = ackToSend,
            flags = TcpFlags.FIN or TcpFlags.ACK,
            window = 0
        )
        closeSession(session.key, sendRstToClient = false)
    }

    private fun runDownstreamReader(session: TcpSession) {
        val rawBuffer = ByteArray(StrictTokenBucket.MAX_TCP_PAYLOAD)
        val inputStream = session.channel.socket().getInputStream()

        while (running.get() && session.state == State.ESTABLISHED) {
            try {
                // Dynamic chunk size prevents bursty reads at low speed caps (e.g. 128 Kbps)
                val maxRead = downloadBucket.recommendedChunkSize()
                    .coerceAtMost(rawBuffer.size)

                val bytesRead = try {
                    inputStream.read(rawBuffer, 0, maxRead)
                } catch (_: java.net.SocketTimeoutException) {
                    // Timeout allows checking running state / idle sweep cleanly
                    continue
                }

                if (bytesRead < 0) {
                    // Upstream closed gracefully -> send FIN+ACK to client
                    val finSeq: Long
                    val finAck: Long
                    synchronized(session.stateLock) {
                        if (session.state != State.ESTABLISHED) break
                        finSeq = session.serverSeq
                        finAck = session.clientNextSeq
                        session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                        session.state = State.CLOSING
                    }
                    sendTcpControl(
                        key = session.key,
                        seq = finSeq,
                        ack = finAck,
                        flags = TcpFlags.FIN or TcpFlags.ACK,
                        window = 0
                    )
                    break
                }

                if (bytesRead == 0) continue

                val totalPacketSize = 40 + bytesRead // IPv4(20) + TCP(20) + payload

                // STRICT zero-overshoot download pacing BEFORE emitting packet to TUN
                if (!downloadBucket.acquire(totalPacketSize)) {
                    break
                }

                val packetSeq: Long
                val packetAck: Long
                synchronized(session.stateLock) {
                    if (session.state != State.ESTABLISHED) break
                    packetSeq = session.serverSeq
                    packetAck = session.clientNextSeq
                    session.serverSeq = (session.serverSeq + bytesRead.toLong()) and 0xFFFFFFFFL
                }

                val responsePacket = Ipv4PacketCodec.buildTcpPacket(
                    sourceIp = session.key.remoteIp,
                    destinationIp = session.key.clientIp,
                    sourcePort = session.key.remotePort,
                    destinationPort = session.key.clientPort,
                    sequenceNumber = packetSeq,
                    acknowledgementNumber = packetAck,
                    flags = TcpFlags.PSH or TcpFlags.ACK,
                    windowSize = uploadBucket.recommendedTcpWindowSize(),
                    payload = rawBuffer,
                    payloadLength = bytesRead,
                    identification = packetIdGen.getAndIncrement()
                )
                writeToTun(responsePacket)
                SpeedLimiterRuntimeState.recordDownload(responsePacket.size)
                session.lastActiveMs = System.currentTimeMillis()
            } catch (_: IOException) {
                closeSession(session.key, sendRstToClient = true)
                return
            }
        }

        closeSession(session.key, sendRstToClient = false)
    }

    private fun sendTcpControl(
        key: FlowKey,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int
    ) {
        val packet = Ipv4PacketCodec.buildTcpPacket(
            sourceIp = key.remoteIp,
            destinationIp = key.clientIp,
            sourcePort = key.remotePort,
            destinationPort = key.clientPort,
            sequenceNumber = seq,
            acknowledgementNumber = ack,
            flags = flags,
            windowSize = window,
            identification = packetIdGen.getAndIncrement()
        )
        writeToTun(packet)
    }

    fun resetAllSessions() {
        sessions.keys.toList().forEach { closeSession(it, sendRstToClient = true) }
    }

    private fun closeSession(key: FlowKey, sendRstToClient: Boolean) {
        val session = sessions.remove(key) ?: return
        var rstSeq = 0L
        var rstAck = 0L
        var shouldSendRst = false

        synchronized(session.stateLock) {
            if (session.state == State.CLOSED) return
            shouldSendRst = sendRstToClient && session.state != State.CLOSING
            rstSeq = session.serverSeq
            rstAck = session.clientNextSeq
            session.state = State.CLOSED
        }

        if (shouldSendRst && running.get()) {
            runCatching {
                sendTcpControl(
                    key = key,
                    seq = rstSeq,
                    ack = rstAck,
                    flags = TcpFlags.RST or TcpFlags.ACK,
                    window = 0
                )
            }
        }
        runCatching { session.channel.close() }
    }

    private fun sweepIdleSessions(aggressive: Boolean = false) {
        val now = System.currentTimeMillis()
        val timeout = if (aggressive) 15_000L else SESSION_IDLE_TIMEOUT_MS
        sessions.values.forEach { session ->
            if (now - session.lastActiveMs > timeout) {
                closeSession(session.key, sendRstToClient = false)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        resetAllSessions()
        sweeper.shutdownNow()
        ioPool.shutdownNow()
    }

    companion object {
        private const val TAG = "AlkamelTcpForwarder"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val SOCKET_READ_TIMEOUT_MS = 3_000
        private const val MAX_TCP_SESSIONS = 256
        private const val SESSION_IDLE_TIMEOUT_MS = 120_000L
    }
}
