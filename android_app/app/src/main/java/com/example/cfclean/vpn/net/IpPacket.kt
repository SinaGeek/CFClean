package com.example.cfclean.vpn.net

/**
 * Minimal IPv4 / TCP / UDP packet helpers used by the userspace tunnel.
 *
 * Android hands us raw IP packets from the TUN file descriptor. To make a normal
 * TCP connection work we must complete the handshake ourselves: answer the SYN
 * with a SYN-ACK, acknowledge every byte the app sends, and emit correctly
 * sequenced packets for the data coming back from the proxy.
 */
object IpPacket {

    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10

    const val SEQ_MASK = 0xFFFFFFFFL

    data class TcpSegment(
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val seq: Long,
        val ack: Long,
        val flags: Int,
        val window: Int,
        val payload: ByteArray
    )

    data class UdpDatagram(
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val payload: ByteArray
    )

    /** Returns the IPv4 protocol number, or -1 when this is not an IPv4 packet. */
    fun ipv4Protocol(packet: ByteArray): Int {
        if (packet.size < 20) return -1
        if ((packet[0].toInt() and 0xFF) ushr 4 != 4) return -1
        return packet[9].toInt() and 0xFF
    }

    fun parseTcp(packet: ByteArray): TcpSegment? {
        if (packet.size < 40) return null
        if ((packet[0].toInt() and 0xFF) ushr 4 != 4) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 20) return null
        if ((packet[9].toInt() and 0xFF) != PROTO_TCP) return null

        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)
        val srcPort = readU16(packet, ihl)
        val dstPort = readU16(packet, ihl + 2)
        val seq = readU32(packet, ihl + 4)
        val ack = readU32(packet, ihl + 8)
        val dataOffset = ((packet[ihl + 12].toInt() and 0xFF) ushr 4) * 4
        if (dataOffset < 20 || packet.size < ihl + dataOffset) return null
        val flags = packet[ihl + 13].toInt() and 0xFF
        val window = readU16(packet, ihl + 14)
        val payload = if (packet.size > ihl + dataOffset) {
            packet.copyOfRange(ihl + dataOffset, packet.size)
        } else {
            ByteArray(0)
        }
        return TcpSegment(srcIp, dstIp, srcPort, dstPort, seq, ack, flags, window, payload)
    }

    fun parseUdp(packet: ByteArray): UdpDatagram? {
        if (packet.size < 28) return null
        if ((packet[0].toInt() and 0xFF) ushr 4 != 4) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 8) return null
        if ((packet[9].toInt() and 0xFF) != PROTO_UDP) return null
        val length = readU16(packet, ihl + 4)
        val payloadEnd = (ihl + length).coerceAtMost(packet.size)
        val payload = if (payloadEnd > ihl + 8) {
            packet.copyOfRange(ihl + 8, payloadEnd)
        } else {
            ByteArray(0)
        }
        return UdpDatagram(
            srcIp = packet.copyOfRange(12, 16),
            dstIp = packet.copyOfRange(16, 20),
            srcPort = readU16(packet, ihl),
            dstPort = readU16(packet, ihl + 2),
            payload = payload
        )
    }

    /**
     * Builds a full IPv4 + TCP packet.
     * [seq] and [ack] are 32-bit sequence numbers held in a Long.
     */
    fun buildTcp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray,
        window: Int = 65535,
        ttl: Int = 64
    ): ByteArray {
        val tcpLength = 20 + payload.size
        val totalLength = 20 + tcpLength
        val out = ByteArray(totalLength)

        // IPv4 header
        out[0] = 0x45
        out[1] = 0
        writeU16(out, 2, totalLength)
        writeU16(out, 4, nextIpId())
        writeU16(out, 6, 0x4000) // Don't fragment
        out[8] = ttl.toByte()
        out[9] = PROTO_TCP.toByte()
        writeU16(out, 10, 0)
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)
        writeU16(out, 10, checksum(out, 0, 20))

        // TCP header
        val tcp = 20
        writeU16(out, tcp, srcPort)
        writeU16(out, tcp + 2, dstPort)
        writeU32(out, tcp + 4, seq)
        writeU32(out, tcp + 8, ack)
        out[tcp + 12] = 0x50 // data offset 5 * 4 = 20 bytes
        out[tcp + 13] = flags.toByte()
        writeU16(out, tcp + 14, window.coerceIn(0, 65535))
        writeU16(out, tcp + 16, 0)
        writeU16(out, tcp + 18, 0)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, tcp + 20, payload.size)
        }

        // TCP checksum with IPv4 pseudo header
        val pseudo = ByteArray(12 + tcpLength)
        System.arraycopy(srcIp, 0, pseudo, 0, 4)
        System.arraycopy(dstIp, 0, pseudo, 4, 4)
        pseudo[8] = 0
        pseudo[9] = PROTO_TCP.toByte()
        writeU16(pseudo, 10, tcpLength)
        System.arraycopy(out, 20, pseudo, 12, tcpLength)
        writeU16(out, tcp + 16, checksum(pseudo, 0, pseudo.size))

        return out
    }

    /** Builds a full IPv4 + UDP packet. */
    fun buildUdp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLength = 8 + payload.size
        val totalLength = 20 + udpLength
        val out = ByteArray(totalLength)

        out[0] = 0x45
        out[1] = 0
        writeU16(out, 2, totalLength)
        writeU16(out, 4, nextIpId())
        writeU16(out, 6, 0x4000)
        out[8] = 64
        out[9] = PROTO_UDP.toByte()
        writeU16(out, 10, 0)
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)
        writeU16(out, 10, checksum(out, 0, 20))

        writeU16(out, 20, srcPort)
        writeU16(out, 22, dstPort)
        writeU16(out, 24, udpLength)
        writeU16(out, 26, 0)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, 28, payload.size)
        }

        val pseudo = ByteArray(12 + udpLength)
        System.arraycopy(srcIp, 0, pseudo, 0, 4)
        System.arraycopy(dstIp, 0, pseudo, 4, 4)
        pseudo[8] = 0
        pseudo[9] = PROTO_UDP.toByte()
        writeU16(pseudo, 10, udpLength)
        System.arraycopy(out, 20, pseudo, 12, udpLength)
        writeU16(out, 26, checksum(pseudo, 0, pseudo.size))

        return out
    }

    /** Signed sequence comparison that copes with 32-bit wraparound. */
    fun compareSeq(a: Long, b: Long): Int {
        val diff = (a - b) and SEQ_MASK
        return when {
            diff == 0L -> 0
            diff < 0x80000000L -> 1
            else -> -1
        }
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun writeU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeU32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private var ipId = 1
    private fun nextIpId(): Int {
        ipId = (ipId + 1) and 0xFFFF
        return ipId
    }
}
