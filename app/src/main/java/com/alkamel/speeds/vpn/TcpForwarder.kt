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
 * Stable, ordered user-space IPv4 TCP proxy over Android [VpnService].
 *
 * Key stability guarantees (prevents ERR_CONNECTION_ABORTED):
 * 1. Strictly ordered per-session FIFO upload queue so TLS/HTTP segments are NEVER written
 *    out of order to the upstream server.
 * 2. Proper TCP half-close (client FIN flushes queued upload data and shuts down only socket
 *    output while keeping downstream reading alive until server EOF).
 * 3. Non-dropping Token Bucket pacing: upload and download chunks are delayed cleanly in
 *    millisecond slices rather than dropping packets.
 * 4. Every upstream [Socket] is protected via `vpnService.protect(socket)`.
 */
class TcpForwarder(
    private val vpnService: VpnService,
    private val downloadBucket: StrictTokenBucket,
    private val uploadBucket: StrictTokenBucket,
    private val writeToTun: (ByteArray) -> Unit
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
            // Only reply RST if this is not a trailing FIN/ACK of an already closed connection
            if (tcp.payload.isNotEmpty() || (!tcp.isFin && !tcp.isAck)) {
                sendTcpControl(
                    key = key,
                    seq = tcp.acknowledgementNumber,
                    ack = (tcp.sequenceNumber + tcp.payload.size.toLong() + if (tcp.isFin) 1L else 0L) and 0xFFFFFFFFL,
                    flags = TcpFlags.RST or TcpFlags.ACK,
                    window = 0
                )
            }
            return
        }

        session.lastActiveMs = System.currentTimeMillis()
        if (tcp.windowSize > 0) {
            session.clientWindow = tcp.windowSize
        }

        if (tcp.payload.isNotEmpty()) {
            enqueueClientPayload(session, ipHeader, tcp)
        }

        if (tcp.isFin) {
            enqueueClientFin(session, tcp)
        } else if (tcp.isAck) {
            // Check if client is ACKing our SERVER_FIN_SENT after both sides finished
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
            if (existing.state == TcpState.CONNECTING) {
                // Retransmitted SYN while upstream connect is in flight
                return
            }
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

                // Send SYN-ACK back to TUN
                sendTcpControl(
                    key = key,
                    seq = synAckSeq,
                    ack = synAckAck,
                    flags = TcpFlags.SYN or TcpFlags.ACK,
                    window = uploadBucket.recommendedTcpWindowSize()
                )

                // Dedicated sequential upload writer preserves exact TCP byte ordering
                ioPool.execute { runUpstreamWriter(session) }

                // Dedicated paced downstream reader streams server data back to TUN
                runDownstreamReader(session)
            } catch (_: IOException) {
                closeSession(key, sendRstToClient = true)
            } catch (e: Exception) {
                Log.w(TAG, "TCP session error: ${e.message}")
                closeSession(key, sendRstToClient = true)
            }
        }
    }

    private fun enqueueClientPayload(session: TcpSession, ipHeader: Ipv4Header, tcp: TcpSegment) {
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
                    // Exact expected in-order segment
                    session.clientNextSeq = (session.clientNextSeq + rawPayload.size.toLong()) and 0xFFFFFFFFL
                    payloadToQueue = rawPayload
                }
                seqDiff < 0L -> {
                    // Retransmitted segment: check if it carries any new bytes beyond clientNextSeq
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
                    // Future out-of-order segment: re-ACK expected sequence so client retransmits cleanly
                    payloadToQueue = null
                }
            }
            ackToSend = session.clientNextSeq
            seqToUse = session.serverSeq
        }

        if (payloadToQueue == null) {
            // Re-ACK expected sequence number
            sendTcpControl(
                key = session.key,
                seq = seqToUse,
                ack = ackToSend,
                flags = TcpFlags.ACK,
                window = uploadBucket.recommendedTcpWindowSize()
            )
            return
        }

        val wireBytes = 40 + payloadToQueue.size
        // Queue in strict FIFO order; if queue is momentarily full, wait briefly rather than dropping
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
        // Enqueue ClientFin AFTER all previously queued data packets so nothing is lost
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
                val event = session.uploadQueue.poll(3_000L, TimeUnit.MILLISECONDS) ?: continue
                when (event) {
                    is UploadEvent.Shutdown -> break
                    is UploadEvent.Data -> {
                        // Pace upload strictly WITHOUT dropping packets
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

                        // ACK received upload data with current dynamic window
                        sendTcpControl(
                            key = session.key,
                            seq = ackSeq,
                            ack = ackNum,
                            flags = TcpFlags.ACK,
                            window = uploadBucket.recommendedTcpWindowSize()
                        )
                    }
                    is UploadEvent.ClientFin -> {
                        // Half-close upstream output ONLY so server can finish sending its response
                        runCatching { session.socket.shutdownOutput() }
                        val ackSeq: Long
                        val ackNum: Long
                        val bothClosed: Boolean
                        synchronized(session.stateLock) {
                            ackSeq = session.serverSeq
                            ackNum = session.clientNextSeq
                            bothClosed = session.serverFinSent
                        }
                        sendTcpControl(
                            key = session.key,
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
        val rawBuffer = ByteArray(StrictTokenBucket.MAX_TCP_PAYLOAD)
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
                    .coerceAtMost(rawBuffer.size)

                val bytesRead = try {
                    inputStream.read(rawBuffer, 0, maxRead)
                } catch (_: SocketTimeoutException) {
                    // Timeout simply lets us check running/state cleanly without aborting the socket
                    continue
                }

                if (bytesRead < 0) {
                    // Remote server finished sending -> send FIN+ACK cleanly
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
                    sendTcpControl(
                        key = session.key,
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

                val totalPacketSize = 40 + bytesRead // IPv4(20) + TCP(20) + payload

                // Strictly pace download BEFORE writing to TUN (delays smoothly, never drops)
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
            }
        } catch (_: IOException) {
            closeSession(session.key, sendRstToClient = true)
            return
        }

        if (session.state == TcpState.CLOSED) {
            closeSession(session.key, sendRstToClient = false)
        }
    }

    private fun signedSeqDiff(a: Long, b: Long): Long {
        return ((a - b).toInt()).toLong()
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
                sendTcpControl(
                    key = key,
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
        private const val SOCKET_READ_TIMEOUT_MS = 3_000
        private const val MAX_TCP_SESSIONS = 256
        private const val MAX_UPLOAD_QUEUE_ITEMS = 512
        private const val SESSION_IDLE_TIMEOUT_MS = 120_000L
    }
}
