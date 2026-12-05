package com.alkamel.speeds.vpn

import java.net.InetAddress
import java.nio.ByteBuffer

object IpProtocols {
    const val TCP = 6
    const val UDP = 17
}

object TcpFlags {
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10
}

data class Ipv4Header(
    val version: Int,
    val headerLength: Int,
    val totalLength: Int,
    val identification: Int,
    val ttl: Int,
    val protocol: Int,
    val sourceIp: Int,
    val destinationIp: Int
) {
    fun destinationInetAddress(): InetAddress = intToInetAddress(destinationIp)
    fun sourceInetAddress(): InetAddress = intToInetAddress(sourceIp)
}

data class TcpSegment(
    val sourcePort: Int,
    val destinationPort: Int,
    val sequenceNumber: Long,
    val acknowledgementNumber: Long,
    val headerLength: Int,
    val flags: Int,
    val windowSize: Int,
    val payload: ByteArray
) {
    val isSyn: Boolean get() = (flags and TcpFlags.SYN) != 0
    val isAck: Boolean get() = (flags and TcpFlags.ACK) != 0
    val isFin: Boolean get() = (flags and TcpFlags.FIN) != 0
    val isRst: Boolean get() = (flags and TcpFlags.RST) != 0
    val isPsh: Boolean get() = (flags and TcpFlags.PSH) != 0
}

data class UdpDatagram(
    val sourcePort: Int,
    val destinationPort: Int,
    val length: Int,
    val payload: ByteArray
)

object Ipv4PacketCodec {

    const val IPV4_MIN_HEADER = 20
    const val TCP_MIN_HEADER = 20
    const val UDP_HEADER_SIZE = 8
    private val EMPTY_BYTES = ByteArray(0)

    fun parseIpv4Header(buffer: ByteArray, length: Int): Ipv4Header? {
        if (length < IPV4_MIN_HEADER) return null
        val versionAndIhl = buffer[0].toInt() and 0xFF
        val version = versionAndIhl ushr 4
        if (version != 4) return null
        val headerLength = (versionAndIhl and 0x0F) * 4
        if (headerLength < IPV4_MIN_HEADER || length < headerLength) return null

        val totalLength = readUInt16(buffer, 2).coerceAtMost(length)
        if (totalLength < headerLength) return null

        val identification = readUInt16(buffer, 4)
        val ttl = buffer[8].toInt() and 0xFF
        val protocol = buffer[9].toInt() and 0xFF
        val srcIp = readInt32(buffer, 12)
        val dstIp = readInt32(buffer, 16)

        return Ipv4Header(
            version = version,
            headerLength = headerLength,
            totalLength = totalLength,
            identification = identification,
            ttl = ttl,
            protocol = protocol,
            sourceIp = srcIp,
            destinationIp = dstIp
        )
    }

    fun parseTcp(buffer: ByteArray, ipHeader: Ipv4Header): TcpSegment? {
        val offset = ipHeader.headerLength
        if (ipHeader.totalLength < offset + TCP_MIN_HEADER) return null

        val srcPort = readUInt16(buffer, offset)
        val dstPort = readUInt16(buffer, offset + 2)
        val seqNum = readUInt32(buffer, offset + 4)
        val ackNum = readUInt32(buffer, offset + 8)
        val dataOffsetBytes = ((buffer[offset + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOffsetBytes < TCP_MIN_HEADER || ipHeader.totalLength < offset + dataOffsetBytes) {
            return null
        }

        val flags = buffer[offset + 13].toInt() and 0xFF
        val windowSize = readUInt16(buffer, offset + 14)

        val payloadStart = offset + dataOffsetBytes
        val payloadLen = (ipHeader.totalLength - payloadStart).coerceAtLeast(0)
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(payloadStart, payloadStart + payloadLen)
        } else {
            EMPTY_BYTES
        }

        return TcpSegment(
            sourcePort = srcPort,
            destinationPort = dstPort,
            sequenceNumber = seqNum,
            acknowledgementNumber = ackNum,
            headerLength = dataOffsetBytes,
            flags = flags,
            windowSize = windowSize,
            payload = payload
        )
    }

    fun parseUdp(buffer: ByteArray, ipHeader: Ipv4Header): UdpDatagram? {
        val offset = ipHeader.headerLength
        if (ipHeader.totalLength < offset + UDP_HEADER_SIZE) return null

        val srcPort = readUInt16(buffer, offset)
        val dstPort = readUInt16(buffer, offset + 2)
        val udpLength = readUInt16(buffer, offset + 4)
        val payloadStart = offset + UDP_HEADER_SIZE
        val maxAvailable = (ipHeader.totalLength - payloadStart).coerceAtLeast(0)
        val payloadLen = (udpLength - UDP_HEADER_SIZE).coerceIn(0, maxAvailable)
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(payloadStart, payloadStart + payloadLen)
        } else {
            EMPTY_BYTES
        }

        return UdpDatagram(
            sourcePort = srcPort,
            destinationPort = dstPort,
            length = udpLength,
            payload = payload
        )
    }

    /**
     * Zero-allocation IPv4+TCP encoder writing directly into a reusable [outBuffer].
     * Returns the exact total packet length written into [outBuffer].
     */
    fun writeTcpPacketInto(
        outBuffer: ByteArray,
        sourceIp: Int,
        destinationIp: Int,
        sourcePort: Int,
        destinationPort: Int,
        sequenceNumber: Long,
        acknowledgementNumber: Long,
        flags: Int,
        windowSize: Int,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLength: Int = 0,
        identification: Int = 0
    ): Int {
        val tcpLength = TCP_MIN_HEADER + payloadLength
        val totalLength = IPV4_MIN_HEADER + tcpLength

        writeIpv4Header(
            packet = outBuffer,
            totalLength = totalLength,
            identification = identification,
            protocol = IpProtocols.TCP,
            sourceIp = sourceIp,
            destinationIp = destinationIp
        )

        val tcpOffset = IPV4_MIN_HEADER
        writeUInt16(outBuffer, tcpOffset, sourcePort)
        writeUInt16(outBuffer, tcpOffset + 2, destinationPort)
        writeUInt32(outBuffer, tcpOffset + 4, sequenceNumber)
        writeUInt32(outBuffer, tcpOffset + 8, acknowledgementNumber)
        outBuffer[tcpOffset + 12] = (5 shl 4).toByte()
        outBuffer[tcpOffset + 13] = (flags and 0xFF).toByte()
        writeUInt16(outBuffer, tcpOffset + 14, windowSize.coerceIn(0, 65_535))
        // Zero checksum and urgent pointer fields on reused buffer
        outBuffer[tcpOffset + 16] = 0
        outBuffer[tcpOffset + 17] = 0
        outBuffer[tcpOffset + 18] = 0
        outBuffer[tcpOffset + 19] = 0

        if (payload != null && payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, outBuffer, tcpOffset + TCP_MIN_HEADER, payloadLength)
        }

        val tcpChecksum = computeTransportChecksum(
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            protocol = IpProtocols.TCP,
            packet = outBuffer,
            transportOffset = tcpOffset,
            transportLength = tcpLength
        )
        writeUInt16(outBuffer, tcpOffset + 16, tcpChecksum)
        return totalLength
    }

    /**
     * Zero-allocation IPv4+UDP encoder writing directly into a reusable [outBuffer].
     * Returns the exact total packet length written into [outBuffer].
     */
    fun writeUdpPacketInto(
        outBuffer: ByteArray,
        sourceIp: Int,
        destinationIp: Int,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size,
        identification: Int = 0
    ): Int {
        val udpLength = UDP_HEADER_SIZE + payloadLength
        val totalLength = IPV4_MIN_HEADER + udpLength

        writeIpv4Header(
            packet = outBuffer,
            totalLength = totalLength,
            identification = identification,
            protocol = IpProtocols.UDP,
            sourceIp = sourceIp,
            destinationIp = destinationIp
        )

        val udpOffset = IPV4_MIN_HEADER
        writeUInt16(outBuffer, udpOffset, sourcePort)
        writeUInt16(outBuffer, udpOffset + 2, destinationPort)
        writeUInt16(outBuffer, udpOffset + 4, udpLength)
        // Zero checksum field on reused buffer
        outBuffer[udpOffset + 6] = 0
        outBuffer[udpOffset + 7] = 0

        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, outBuffer, udpOffset + UDP_HEADER_SIZE, payloadLength)
        }

        val udpChecksum = computeTransportChecksum(
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            protocol = IpProtocols.UDP,
            packet = outBuffer,
            transportOffset = udpOffset,
            transportLength = udpLength
        )
        writeUInt16(outBuffer, udpOffset + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)
        return totalLength
    }

    fun buildTcpPacket(
        sourceIp: Int,
        destinationIp: Int,
        sourcePort: Int,
        destinationPort: Int,
        sequenceNumber: Long,
        acknowledgementNumber: Long,
        flags: Int,
        windowSize: Int,
        payload: ByteArray = EMPTY_BYTES,
        payloadLength: Int = payload.size,
        identification: Int = 0
    ): ByteArray {
        val packet = ByteArray(IPV4_MIN_HEADER + TCP_MIN_HEADER + payloadLength)
        writeTcpPacketInto(
            outBuffer = packet,
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            sourcePort = sourcePort,
            destinationPort = destinationPort,
            sequenceNumber = sequenceNumber,
            acknowledgementNumber = acknowledgementNumber,
            flags = flags,
            windowSize = windowSize,
            payload = payload,
            payloadOffset = 0,
            payloadLength = payloadLength,
            identification = identification
        )
        return packet
    }

    fun buildUdpPacket(
        sourceIp: Int,
        destinationIp: Int,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray,
        payloadLength: Int = payload.size,
        identification: Int = 0
    ): ByteArray {
        val packet = ByteArray(IPV4_MIN_HEADER + UDP_HEADER_SIZE + payloadLength)
        writeUdpPacketInto(
            outBuffer = packet,
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            sourcePort = sourcePort,
            destinationPort = destinationPort,
            payload = payload,
            payloadOffset = 0,
            payloadLength = payloadLength,
            identification = identification
        )
        return packet
    }

    private fun writeIpv4Header(
        packet: ByteArray,
        totalLength: Int,
        identification: Int,
        protocol: Int,
        sourceIp: Int,
        destinationIp: Int
    ) {
        packet[0] = 0x45.toByte()
        packet[1] = 0x00.toByte()
        writeUInt16(packet, 2, totalLength)
        writeUInt16(packet, 4, identification and 0xFFFF)
        packet[6] = 0x40.toByte() // Don't Fragment
        packet[7] = 0x00.toByte()
        packet[8] = 64.toByte() // TTL
        packet[9] = protocol.toByte()
        // Zero checksum field on reused buffer before computing
        packet[10] = 0
        packet[11] = 0
        writeInt32(packet, 12, sourceIp)
        writeInt32(packet, 16, destinationIp)

        val ipChecksum = computeChecksum(packet, 0, IPV4_MIN_HEADER)
        writeUInt16(packet, 10, ipChecksum)
    }

    fun computeChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    fun computeTransportChecksum(
        sourceIp: Int,
        destinationIp: Int,
        protocol: Int,
        packet: ByteArray,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        var sum = 0L
        sum += (sourceIp ushr 16) and 0xFFFF
        sum += sourceIp and 0xFFFF
        sum += (destinationIp ushr 16) and 0xFFFF
        sum += destinationIp and 0xFFFF
        sum += protocol and 0xFF
        sum += transportLength and 0xFFFF

        var i = transportOffset
        val end = transportOffset + transportLength
        while (i + 1 < end) {
            val word = ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (packet[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun readInt32(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        return readInt32(data, offset).toLong() and 0xFFFFFFFFL
    }

    private fun writeUInt16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeInt32(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeUInt32(data: ByteArray, offset: Int, value: Long) {
        writeInt32(data, offset, (value and 0xFFFFFFFFL).toInt())
    }
}

fun intToInetAddress(ip: Int): InetAddress {
    val bytes = ByteBuffer.allocate(4).putInt(ip).array()
    return InetAddress.getByAddress(bytes)
}
