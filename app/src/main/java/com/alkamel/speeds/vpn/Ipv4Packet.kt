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

    private const val IPV4_MIN_HEADER = 20
    private const val TCP_MIN_HEADER = 20
    private const val UDP_HEADER_SIZE = 8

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
            ByteArray(0)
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
            ByteArray(0)
        }

        return UdpDatagram(
            sourcePort = srcPort,
            destinationPort = dstPort,
            length = udpLength,
            payload = payload
        )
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
        payload: ByteArray = ByteArray(0),
        payloadLength: Int = payload.size,
        identification: Int = 0
    ): ByteArray {
        val tcpLength = TCP_MIN_HEADER + payloadLength
        val totalLength = IPV4_MIN_HEADER + tcpLength
        val packet = ByteArray(totalLength)

        // IPv4 Header
        writeIpv4Header(
            packet = packet,
            totalLength = totalLength,
            identification = identification,
            protocol = IpProtocols.TCP,
            sourceIp = sourceIp,
            destinationIp = destinationIp
        )

        // TCP Header
        val tcpOffset = IPV4_MIN_HEADER
        writeUInt16(packet, tcpOffset, sourcePort)
        writeUInt16(packet, tcpOffset + 2, destinationPort)
        writeUInt32(packet, tcpOffset + 4, sequenceNumber)
        writeUInt32(packet, tcpOffset + 8, acknowledgementNumber)
        packet[tcpOffset + 12] = (5 shl 4).toByte() // 20 bytes header
        packet[tcpOffset + 13] = (flags and 0xFF).toByte()
        writeUInt16(packet, tcpOffset + 14, windowSize.coerceIn(0, 65_535))
        // Checksum (16..17) and urgent pointer (18..19) stay 0 before calculation

        if (payloadLength > 0) {
            System.arraycopy(payload, 0, packet, tcpOffset + TCP_MIN_HEADER, payloadLength)
        }

        val tcpChecksum = computeTransportChecksum(
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            protocol = IpProtocols.TCP,
            packet = packet,
            transportOffset = tcpOffset,
            transportLength = tcpLength
        )
        writeUInt16(packet, tcpOffset + 16, tcpChecksum)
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
        val udpLength = UDP_HEADER_SIZE + payloadLength
        val totalLength = IPV4_MIN_HEADER + udpLength
        val packet = ByteArray(totalLength)

        writeIpv4Header(
            packet = packet,
            totalLength = totalLength,
            identification = identification,
            protocol = IpProtocols.UDP,
            sourceIp = sourceIp,
            destinationIp = destinationIp
        )

        val udpOffset = IPV4_MIN_HEADER
        writeUInt16(packet, udpOffset, sourcePort)
        writeUInt16(packet, udpOffset + 2, destinationPort)
        writeUInt16(packet, udpOffset + 4, udpLength)

        if (payloadLength > 0) {
            System.arraycopy(payload, 0, packet, udpOffset + UDP_HEADER_SIZE, payloadLength)
        }

        val udpChecksum = computeTransportChecksum(
            sourceIp = sourceIp,
            destinationIp = destinationIp,
            protocol = IpProtocols.UDP,
            packet = packet,
            transportOffset = udpOffset,
            transportLength = udpLength
        )
        // RFC 768: If computed UDP checksum is 0, transmit as 0xFFFF
        writeUInt16(packet, udpOffset + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)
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
        packet[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        packet[1] = 0x00.toByte()
        writeUInt16(packet, 2, totalLength)
        writeUInt16(packet, 4, identification and 0xFFFF)
        packet[6] = 0x40.toByte() // Don't Fragment flag
        packet[7] = 0x00.toByte()
        packet[8] = 64.toByte() // TTL
        packet[9] = protocol.toByte()
        // Checksum bytes 10..11 zeroed before calculation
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
        // IPv4 pseudo-header
        sum += (sourceIp ushr 16) and 0xFFFF
        sum += sourceIp and 0xFFFF
        sum += (destinationIp ushr 16) and 0xFFFF
        sum += destinationIp and 0xFFFF
        sum += protocol and 0xFF
        sum += transportLength and 0xFFFF

        // Transport header + payload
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
