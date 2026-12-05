package com.alkamel.speeds.vpn

import android.net.VpnService
import android.util.Log
import com.alkamel.speeds.data.SpeedLimiterRuntimeState
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Low-memory, zero-busy-loop, strictly ordered user-space IPv4 TCP proxy over [VpnService].
 *
 * Optimizations:
 * - Fixed reusable byte buffers (16KB read buffer, 2KB TX packet buffer, 64B control buffer)
 *   per session eliminate per-packet heap churn and GC pauses.
 * - Pure blocking I/O (`uploadQueue.take()`, 30s socket read timeout) guarantees near-0% idle CPU.
 * - Strict FIFO upload queue + proper TCP half-close prevents ERR_CONNECTION_ABORTED.
 */
class TcpForwarder(
    private val vpnService: VpnService,
    private val downloadBucket: StrictTokenBucket,
    private val uploadBucket: StrictTokenBucket,
    private val writeToTun: (ByteArray, Int) -> Unit
) {
    private enum class TcpState {
        CONNECTING,
        ESTABLISHED,
        CLIENT_FIN_RECEIVED,
        SERVER_FIN_SENT,
        CLOSED
    }

    private sealed class UploadEvent {
        class Data(val payload: ByteArray, val wirePacketBytes: Int) : UploadEvent()
        data object ClientFin : UploadEvent()
        data object Shutdown : UploadEvent()
    }

    private inner class TcpSession(
        val key: FlowKey,
        val socket: Socket,
        initialClientSeq: Long
    ) {
        val stateLock = Any()
        val uploadQueue = LinkedBlockingQueue<UploadEvent>(MAX_UPLOAD_QUEUE_ITEMS)
        val controlPacketBuffer = ByteArray(CONTROL_PACKET_SIZE)

        @Volatile
        var state: TcpState = TcpState.CONNECTING

        var serverSeq: Long = Random.nextLong(100_000L, 1_000_000_000L)
        var clientNextSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL

        @Volatile
        var clientWindow: Int = 65_535

        @Volatile
        var lastActiveMs: Long = System.currentTimeMillis()

        @Volatile
        var clientFinAcked: Boolean = false

        @Volatile
        var serverFinSent: Boolean = false
    }

    private val sessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val running = AtomicBoolean(false)
    private val packetIdGen = AtomicInteger(1)
    private val sharedControlBuffer = ByteArray(CONTROL_PACKET_SIZE)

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
            { sweepIdleSessions(aggressive = false) },
            30L,
            30L,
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
            if (tcp.payload.isNotEmpty() || (!tcp.isFin && !tcp.isAck)) {
                synchronized(sharedControlBuffer) {
                    sendTcpControlInto(
                        buffer = sharedControlBuffer,
                        key = key,
                        seq = tcp.acknowledgementNumber,
                        ack = (tcp.sequenceNumber + tcp.payload.size.toLong() + if (tcp.isFin) 1L else 0L) and 0xFFFFFFFFL,
                        flags = TcpFlags.RST or TcpFlags.ACK,
                        window = 0
                    )
                }
            }
            return
        }

        session.lastActiveMs = System.currentTimeMillis()
        if (tcp.windowSize > 0) {
            session.clientWindow = tcp.windowSize
        }

        if (tcp.payload.isNotEmpty()) {
            enqueueClientPayload(session, tcp)
        }

        if (tcp.isFin) {
            enqueueClientFin(session, tcp)
        } else if (tcp.isAck) {
            val shouldCloseNow = synchronized(session.stateLock) {
                session.serverFinSent && session.clientFinAcked
            }
            if (shouldCloseNow) {
                closeSession(key, sendRstToClient = false)
            }
        }
    }

    private fun handleSyn(key: FlowKey, ipHeader: Ipv4Header, tcp: TcpSegment) {
        sessions[key]?.let { existing ->
            if (existing.state == TcpState.CONNECTING) return
            closeSession(key, sendRstToClient = false)
        }

        if (sessions.size >= MAX_TCP_SESSIONS) {
            sweepIdleSessions(aggressive = true)
        }

        val socket = Socket()
        val session = TcpSession(key, socket, tcp.sequenceNumber)
        sessions[key] = session

        ioPool.execute {
            if (!running.get() || session.state == TcpState.CLOSED) {
                closeSession(key, sendRstToClient = false)
                return@execute
            }
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS
                runCatching {
                    socket.receiveBufferSize = downloadBucket.recommendedTcpWindowSize().coerceIn(8_192, 65_536)
                }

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
                    if (session.state != TcpState.CONNECTING || !running.get()) {
                        closeSession(key, sendRstToClient = false)
                        return@execute
                    }
                    synAckSeq = session.serverSeq
                    synAckAck = session.clientNextSeq
                    session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                    session.state = TcpState.ESTABLISHED
                }

                sendSessionControl(
                    session = session,
                    seq = synAckSeq,
                    ack = synAckAck,
                    flags = TcpFlags.SYN or TcpFlags.ACK,
                    window = uploadBucket.recommendedTcpWindowSize()
                )

                ioPool.execute { runUpstreamWriter(session) }
                runDownstreamReader(session)
            } catch (_: IOException) {
                closeSession(key, sendRstToClient = true)
            } catch (e: Exception) {
                Log.w(TAG, "TCP session error: ${e.message}")
                closeSession(key, sendRstToClient = true)
            }
        }
    }

    private fun enqueueClientPayload(session: TcpSession, tcp: TcpSegment) {
        val rawPayload = tcp.payload
        val payloadToQueue: ByteArray?
        val ackToSend: Long
        val seqToUse: Long

        synchronized(session.stateLock) {
            if (session.state == TcpState.CLOSED || session.state == TcpState.CLIENT_FIN_RECEIVED) {
                return
            }

            val seqDiff = signedSeqDiff(tcp.sequenceNumber, session.clientNextSeq)
            when {
                seqDiff == 0L -> {
                    session.clientNextSeq = (session.clientNextSeq + rawPayload.size.toLong()) and 0xFFFFFFFFL
                    payloadToQueue = rawPayload
                }
                seqDiff < 0L -> {
                    val overlap = (-seqDiff).toInt()
                    if (overlap < rawPayload.size) {
                        val newBytes = rawPayload.copyOfRange(overlap, rawPayload.size)
                        session.clientNextSeq = (session.clientNextSeq + newBytes.size.toLong()) and 0xFFFFFFFFL
                        payloadToQueue = newBytes
                    } else {
                        payloadToQueue = null
                    }
                }
                else -> {
                    payloadToQueue = null
                }
            }
            ackToSend = session.clientNextSeq
            seqToUse = session.serverSeq
        }

        if (payloadToQueue == null) {
            sendSessionControl(
                session = session,
                seq = seqToUse,
                ack = ackToSend,
                flags = TcpFlags.ACK,
                window = uploadBucket.recommendedTcpWindowSize()
            )
            return
        }

        val wireBytes = 40 + payloadToQueue.size
        val event = UploadEvent.Data(payloadToQueue, wireBytes)
        if (!session.uploadQueue.offer(event)) {
            ioPool.execute {
                runCatching {
                    if (session.state != TcpState.CLOSED) {
                        session.uploadQueue.offer(event, 2_000L, TimeUnit.MILLISECONDS)
                    }
                }
            }
        }
    }

    private fun enqueueClientFin(session: TcpSession, tcp: TcpSegment) {
        synchronized(session.stateLock) {
            if (session.state == TcpState.CLOSED || session.clientFinAcked) return
            val expectedFinSeq = (tcp.sequenceNumber + tcp.payload.size.toLong()) and 0xFFFFFFFFL
            if (signedSeqDiff(expectedFinSeq, session.clientNextSeq) <= 0L) {
                session.clientNextSeq = (expectedFinSeq + 1L) and 0xFFFFFFFFL
                session.clientFinAcked = true
                if (session.state == TcpState.ESTABLISHED) {
                    session.state = TcpState.CLIENT_FIN_RECEIVED
                }
            }
        }
        session.uploadQueue.offer(UploadEvent.ClientFin)
    }

    private fun runUpstreamWriter(session: TcpSession) {
        val outputStream = try {
            session.socket.getOutputStream()
        } catch (_: IOException) {
            closeSession(session.key, sendRstToClient = true)
            return
        }

        try {
            while (running.get() && session.state != TcpState.CLOSED) {
                // Pure blocking take() — 0% CPU when idle; wakes immediately on Shutdown or data
                val event = session.uploadQueue.take()
                when (event) {
                    is UploadEvent.Shutdown -> break
                    is UploadEvent.Data -> {
                        if (!uploadBucket.acquire(event.wirePacketBytes)) break

                        outputStream.write(event.payload)
                        outputStream.flush()

                        SpeedLimiterRuntimeState.recordUpload(event.wirePacketBytes)
                        session.lastActiveMs = System.currentTimeMillis()

                        val ackSeq: Long
                        val ackNum: Long
                        synchronized(session.stateLock) {
                            if (session.state == TcpState.CLOSED) break
                            ackSeq = session.serverSeq
                            ackNum = session.clientNextSeq
                        }

                        sendSessionControl(
                            session = session,
                            seq = ackSeq,
                            ack = ackNum,
                            flags = TcpFlags.ACK,
                            window = uploadBucket.recommendedTcpWindowSize()
                        )
                    }
                    is UploadEvent.ClientFin -> {
                        runCatching { session.socket.shutdownOutput() }
                        val ackSeq: Long
                        val ackNum: Long
                        val bothClosed: Boolean
                        synchronized(session.stateLock) {
                            ackSeq = session.serverSeq
                            ackNum = session.clientNextSeq
                            bothClosed = session.serverFinSent
                        }
                        sendSessionControl(
                            session = session,
                            seq = ackSeq,
                            ack = ackNum,
                            flags = TcpFlags.ACK,
                            window = uploadBucket.recommendedTcpWindowSize()
                        )
                        if (bothClosed) {
                            closeSession(session.key, sendRstToClient = false)
                        }
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: IOException) {
            closeSession(session.key, sendRstToClient = true)
        }
    }

    private fun runDownstreamReader(session: TcpSession) {
        // Fixed reusable buffers per session — zero allocation per downstream TCP segment
        val readBuffer = ByteArray(DOWNSTREAM_READ_BUFFER_SIZE)
        val txPacketBuffer = ByteArray(TX_PACKET_BUFFER_SIZE)
        val inputStream = try {
            session.socket.getInputStream()
        } catch (_: IOException) {
            closeSession(session.key, sendRstToClient = true)
            return
        }

        try {
            while (running.get() &&
                (session.state == TcpState.ESTABLISHED || session.state == TcpState.CLIENT_FIN_RECEIVED)
            ) {
                val maxRead = downloadBucket.recommendedChunkSize()
                    .coerceAtMost(StrictTokenBucket.MAX_TCP_PAYLOAD)

                val bytesRead = try {
                    inputStream.read(readBuffer, 0, maxRead)
                } catch (_: SocketTimeoutException) {
                    continue
                }

                if (bytesRead < 0) {
                    val finSeq: Long
                    val finAck: Long
                    val bothDone: Boolean
                    synchronized(session.stateLock) {
                        if (session.state == TcpState.CLOSED) break
                        finSeq = session.serverSeq
                        finAck = session.clientNextSeq
                        session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                        session.serverFinSent = true
                        bothDone = session.clientFinAcked
                        session.state = TcpState.SERVER_FIN_SENT
                    }
                    sendSessionControl(
                        session = session,
                        seq = finSeq,
                        ack = finAck,
                        flags = TcpFlags.FIN or TcpFlags.ACK,
                        window = uploadBucket.recommendedTcpWindowSize()
                    )
                    if (bothDone) {
                        closeSession(session.key, sendRstToClient = false)
                    }
                    return
                }

                if (bytesRead == 0) continue

                val totalPacketSize = 40 + bytesRead
                if (!downloadBucket.acquire(totalPacketSize)) {
                    break
                }

                val packetSeq: Long
                val packetAck: Long
                synchronized(session.stateLock) {
                    if (session.state == TcpState.CLOSED) break
                    packetSeq = session.serverSeq
                    packetAck = session.clientNextSeq
                    session.serverSeq = (session.serverSeq + bytesRead.toLong()) and 0xFFFFFFFFL
                }

                val packetLen = Ipv4PacketCodec.writeTcpPacketInto(
                    outBuffer = txPacketBuffer,
                    sourceIp = session.key.remoteIp,
                    destinationIp = session.key.clientIp,
                    sourcePort = session.key.remotePort,
                    destinationPort = session.key.clientPort,
                    sequenceNumber = packetSeq,
                    acknowledgementNumber = packetAck,
                    flags = TcpFlags.PSH or TcpFlags.ACK,
                    windowSize = uploadBucket.recommendedTcpWindowSize(),
                    payload = readBuffer,
                    payloadOffset = 0,
                    payloadLength = bytesRead,
                    identification = packetIdGen.getAndIncrement()
                )
                writeToTun(txPacketBuffer, packetLen)
                SpeedLimiterRuntimeState.recordDownload(packetLen)
                session.lastActiveMs = System.currentTimeMillis()
            }
        } catch (_: IOException) {
            closeSession(session.key, sendRstToClient = true)
            return
        }

        if (session.state == TcpState.CLOSED) {
            closeSession(session.key, sendRstToClient = false)
        }
    }

    private fun signedSeqDiff(a: Long, b: Long): Long = ((a - b).toInt()).toLong()

    private fun sendSessionControl(
        session: TcpSession,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int
    ) {
        synchronized(session.controlPacketBuffer) {
            sendTcpControlInto(
                buffer = session.controlPacketBuffer,
                key = session.key,
                seq = seq,
                ack = ack,
                flags = flags,
                window = window
            )
        }
    }

    private fun sendTcpControlInto(
        buffer: ByteArray,
        key: FlowKey,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int
    ) {
        val len = Ipv4PacketCodec.writeTcpPacketInto(
            outBuffer = buffer,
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
        writeToTun(buffer, len)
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
            if (session.state == TcpState.CLOSED) return
            shouldSendRst = sendRstToClient &&
                session.state != TcpState.SERVER_FIN_SENT &&
                !session.serverFinSent
            rstSeq = session.serverSeq
            rstAck = session.clientNextSeq
            session.state = TcpState.CLOSED
        }

        session.uploadQueue.clear()
        session.uploadQueue.offer(UploadEvent.Shutdown)

        if (shouldSendRst && running.get()) {
            runCatching {
                sendSessionControl(
                    session = session,
                    seq = rstSeq,
                    ack = rstAck,
                    flags = TcpFlags.RST or TcpFlags.ACK,
                    window = 0
                )
            }
        }
        runCatching { session.socket.close() }
    }

    private fun sweepIdleSessions(aggressive: Boolean) {
        val now = System.currentTimeMillis()
        val timeout = if (aggressive) 15_000L else SESSION_IDLE_TIMEOUT_MS
        sessions.values.forEach { session ->
            val effectiveTimeout = if (session.serverFinSent) 10_000L else timeout
            if (now - session.lastActiveMs > effectiveTimeout) {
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
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val SOCKET_READ_TIMEOUT_MS = 30_000
        private const val DOWNSTREAM_READ_BUFFER_SIZE = 16_384
        private const val TX_PACKET_BUFFER_SIZE = 2_048
        private const val CONTROL_PACKET_SIZE = 64
        private const val MAX_TCP_SESSIONS = 256
        private const val MAX_UPLOAD_QUEUE_ITEMS = 512
        private const val SESSION_IDLE_TIMEOUT_MS = 120_000L
    }
}
