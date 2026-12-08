package com.example.cfclean.vpn

import android.util.Log
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.vpn.client.ProxyConnection
import com.example.cfclean.vpn.client.ProxyConnections
import com.example.cfclean.vpn.net.IpPacket
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Userspace TUN packet multiplexer:
 * - Terminates IPv4 TCP connections from the TUN device and relays each stream
 *   over its own [ProxyConnection] (VLESS, Shadowsocks, SOCKS5, HTTP CONNECT).
 * - Converts UDP port 53 (DNS) queries into DNS-over-TCP over [ProxyConnection]
 *   so DNS resolution works across all proxy protocols.
 */
class TunPacketHandler(
    private val node: ProxyNode,
    private val writeToTun: (ByteArray) -> Unit
) {
    private val tag = "TunPacketHandler"
    private val executor = Executors.newCachedThreadPool()
    private val sessions = ConcurrentHashMap<SessionKey, TcpSession>()
    @Volatile
    private var stopped = false

    private data class SessionKey(
        val srcIp: String,
        val srcPort: Int,
        val dstIp: String,
        val dstPort: Int
    )

    fun verifyAndStart(
        onConnected: (pingMs: Long) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        executor.execute {
            try {
                ProxyConnections.unsupportedReason(node)?.let { reason ->
                    onError(IllegalArgumentException(reason))
                    return@execute
                }
                val ping = ProxyConnections.testConnect(
                    node = node,
                    targetHost = "1.1.1.1",
                    targetPort = 80,
                    timeoutMs = 12000
                )
                if (ping < 0) {
                    onError(Exception("Proxy handshake failed for ${node.name} (${node.transportLabel})"))
                    return@execute
                }
                if (!stopped) onConnected(ping)
            } catch (e: Throwable) {
                onError(e)
            }
        }
    }

    fun processPacket(packet: ByteArray) {
        if (stopped || packet.isEmpty()) return
        when (IpPacket.ipv4Protocol(packet)) {
            IpPacket.PROTO_TCP -> IpPacket.parseTcp(packet)?.let { handleTcp(it) }
            IpPacket.PROTO_UDP -> IpPacket.parseUdp(packet)?.let { handleUdp(it) }
        }
    }

    private fun handleTcp(seg: IpPacket.TcpSegment) {
        val srcIpStr = formatIp(seg.srcIp)
        val dstIpStr = formatIp(seg.dstIp)
        val key = SessionKey(srcIpStr, seg.srcPort, dstIpStr, seg.dstPort)

        if ((seg.flags and IpPacket.RST) != 0) {
            sessions.remove(key)?.close()
            return
        }

        if ((seg.flags and IpPacket.SYN) != 0 && (seg.flags and IpPacket.ACK) == 0) {
            val existing = sessions[key]
            if (existing != null) {
                existing.onDuplicateSyn()
                return
            }
            val session = TcpSession(key, seg.srcIp, seg.dstIp, seg.srcPort, seg.dstPort, seg.seq)
            sessions[key] = session
            session.open()
            return
        }

        val session = sessions[key] ?: run {
            // Unknown connection: send RST so the client doesn't stall.
            if ((seg.flags and IpPacket.RST) == 0) {
                val rst = IpPacket.buildTcp(
                    srcIp = seg.dstIp,
                    dstIp = seg.srcIp,
                    srcPort = seg.dstPort,
                    dstPort = seg.srcPort,
                    seq = seg.ack,
                    ack = (seg.seq + seg.payload.size + if ((seg.flags and IpPacket.FIN) != 0) 1 else 0) and IpPacket.SEQ_MASK,
                    flags = IpPacket.RST or IpPacket.ACK,
                    payload = ByteArray(0)
                )
                writeToTun(rst)
            }
            return
        }

        session.onSegment(seg)
    }

    private fun handleUdp(dgram: IpPacket.UdpDatagram) {
        // Relay DNS (port 53) via DNS-over-TCP through the proxy.
        if (dgram.dstPort != 53 || dgram.payload.isEmpty()) return
        val dnsHost = formatIp(dgram.dstIp)
        executor.execute {
            if (stopped) return@execute
            val conn = try {
                ProxyConnections.create(node)
            } catch (_: Exception) {
                return@execute
            }
            val buffer = ByteArrayOutputStream()
            var expectedLen = -1
            val lock = Object()
            var done = false

            conn.start(dnsHost, 53, object : ProxyConnection.Listener {
                override fun onOpen() {
                    val framed = ByteArray(2 + dgram.payload.size)
                    framed[0] = ((dgram.payload.size ushr 8) and 0xFF).toByte()
                    framed[1] = (dgram.payload.size and 0xFF).toByte()
                    System.arraycopy(dgram.payload, 0, framed, 2, dgram.payload.size)
                    conn.write(framed)
                }

                override fun onData(data: ByteArray) {
                    synchronized(lock) {
                        if (done) return
                        buffer.write(data)
                        val bytes = buffer.toByteArray()
                        if (expectedLen < 0 && bytes.size >= 2) {
                            expectedLen = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
                        }
                        if (expectedLen in 1..4096 && bytes.size >= 2 + expectedLen) {
                            val reply = bytes.copyOfRange(2, 2 + expectedLen)
                            done = true
                            val udpReply = IpPacket.buildUdp(
                                srcIp = dgram.dstIp,
                                dstIp = dgram.srcIp,
                                srcPort = dgram.dstPort,
                                dstPort = dgram.srcPort,
                                payload = reply
                            )
                            writeToTun(udpReply)
                            conn.close()
                            lock.notifyAll()
                        }
                    }
                }

                override fun onClosed(error: Throwable?) {
                    synchronized(lock) {
                        done = true
                        lock.notifyAll()
                    }
                }
            })

            synchronized(lock) {
                if (!done) lock.wait(6000)
            }
            conn.close()
        }
    }

    private inner class TcpSession(
        private val key: SessionKey,
        private val clientIp: ByteArray,
        private val serverIp: ByteArray,
        private val clientPort: Int,
        private val serverPort: Int,
        initialClientSeq: Long
    ) {
        private val lock = Any()
        private val serverSeq = AtomicLong(Random.nextLong(10000L, 1_000_000_000L))
        private var clientNextSeq = (initialClientSeq + 1) and IpPacket.SEQ_MASK
        private var state = State.CONNECTING
        private var conn: ProxyConnection? = null
        private var finSent = false

        fun open() {
            executor.execute {
                if (stopped) return@execute
                val connection = try {
                    ProxyConnections.create(node)
                } catch (e: Exception) {
                    sendRst()
                    sessions.remove(key)
                    return@execute
                }
                synchronized(lock) {
                    if (state == State.CLOSED || stopped) {
                        connection.close()
                        return@execute
                    }
                    conn = connection
                }

                connection.start(key.dstIp, serverPort, object : ProxyConnection.Listener {
                    override fun onOpen() {
                        synchronized(lock) {
                            if (state != State.CONNECTING || stopped) return
                            state = State.ESTABLISHED
                            val seq = serverSeq.getAndIncrement() and IpPacket.SEQ_MASK
                            writeToTun(
                                IpPacket.buildTcp(
                                    srcIp = serverIp,
                                    dstIp = clientIp,
                                    srcPort = serverPort,
                                    dstPort = clientPort,
                                    seq = seq,
                                    ack = clientNextSeq,
                                    flags = IpPacket.SYN or IpPacket.ACK,
                                    payload = ByteArray(0)
                                )
                            )
                        }
                    }

                    override fun onData(data: ByteArray) {
                        if (data.isEmpty() || stopped) return
                        var offset = 0
                        while (offset < data.size) {
                            val chunkLen = minOf(1380, data.size - offset)
                            val chunk = data.copyOfRange(offset, offset + chunkLen)
                            offset += chunkLen
                            synchronized(lock) {
                                if (state == State.CLOSED) return
                                val seq = serverSeq.getAndAdd(chunk.size.toLong()) and IpPacket.SEQ_MASK
                                writeToTun(
                                    IpPacket.buildTcp(
                                        srcIp = serverIp,
                                        dstIp = clientIp,
                                        srcPort = serverPort,
                                        dstPort = clientPort,
                                        seq = seq,
                                        ack = clientNextSeq,
                                        flags = IpPacket.PSH or IpPacket.ACK,
                                        payload = chunk
                                    )
                                )
                            }
                        }
                    }

                    override fun onClosed(error: Throwable?) {
                        synchronized(lock) {
                            if (state == State.CLOSED) return
                            if (state == State.CONNECTING) {
                                sendRstLocked()
                            } else if (!finSent) {
                                finSent = true
                                val seq = serverSeq.getAndIncrement() and IpPacket.SEQ_MASK
                                writeToTun(
                                    IpPacket.buildTcp(
                                        srcIp = serverIp,
                                        dstIp = clientIp,
                                        srcPort = serverPort,
                                        dstPort = clientPort,
                                        seq = seq,
                                        ack = clientNextSeq,
                                        flags = IpPacket.FIN or IpPacket.ACK,
                                        payload = ByteArray(0)
                                    )
                                )
                            }
                            state = State.CLOSED
                        }
                        sessions.remove(key)
                    }
                })
            }
        }

        fun onDuplicateSyn() {
            synchronized(lock) {
                if (state == State.ESTABLISHED) {
                    val synSeq = (serverSeq.get() - 1) and IpPacket.SEQ_MASK
                    writeToTun(
                        IpPacket.buildTcp(
                            srcIp = serverIp,
                            dstIp = clientIp,
                            srcPort = serverPort,
                            dstPort = clientPort,
                            seq = synSeq,
                            ack = clientNextSeq,
                            flags = IpPacket.SYN or IpPacket.ACK,
                            payload = ByteArray(0)
                        )
                    )
                }
            }
        }

        fun onSegment(seg: IpPacket.TcpSegment) {
            var forward: ByteArray? = null
            var shouldClose = false
            synchronized(lock) {
                if (state == State.CLOSED) return

                if (seg.payload.isNotEmpty()) {
                    val cmp = IpPacket.compareSeq(seg.seq, clientNextSeq)
                    if (cmp == 0) {
                        clientNextSeq = (clientNextSeq + seg.payload.size) and IpPacket.SEQ_MASK
                        forward = seg.payload
                        writeToTun(
                            IpPacket.buildTcp(
                                srcIp = serverIp,
                                dstIp = clientIp,
                                srcPort = serverPort,
                                dstPort = clientPort,
                                seq = serverSeq.get() and IpPacket.SEQ_MASK,
                                ack = clientNextSeq,
                                flags = IpPacket.ACK,
                                payload = ByteArray(0)
                            )
                        )
                    } else if (cmp < 0) {
                        // Duplicate / retransmission: re-ACK current position.
                        writeToTun(
                            IpPacket.buildTcp(
                                srcIp = serverIp,
                                dstIp = clientIp,
                                srcPort = serverPort,
                                dstPort = clientPort,
                                seq = serverSeq.get() and IpPacket.SEQ_MASK,
                                ack = clientNextSeq,
                                flags = IpPacket.ACK,
                                payload = ByteArray(0)
                            )
                        )
                    }
                }

                if ((seg.flags and IpPacket.FIN) != 0) {
                    clientNextSeq = (clientNextSeq + 1) and IpPacket.SEQ_MASK
                    val seq = if (!finSent) {
                        finSent = true
                        serverSeq.getAndIncrement() and IpPacket.SEQ_MASK
                    } else {
                        serverSeq.get() and IpPacket.SEQ_MASK
                    }
                    writeToTun(
                        IpPacket.buildTcp(
                            srcIp = serverIp,
                            dstIp = clientIp,
                            srcPort = serverPort,
                            dstPort = clientPort,
                            seq = seq,
                            ack = clientNextSeq,
                            flags = IpPacket.FIN or IpPacket.ACK,
                            payload = ByteArray(0)
                        )
                    )
                    state = State.CLOSED
                    shouldClose = true
                }
            }

            forward?.let { data ->
                executor.execute {
                    try {
                        conn?.write(data)
                    } catch (e: Exception) {
                        Log.w(tag, "Forward write failed: ${e.message}")
                        close()
                    }
                }
            }

            if (shouldClose) {
                close()
                sessions.remove(key)
            }
        }

        private fun sendRst() {
            synchronized(lock) { sendRstLocked() }
        }

        private fun sendRstLocked() {
            writeToTun(
                IpPacket.buildTcp(
                    srcIp = serverIp,
                    dstIp = clientIp,
                    srcPort = serverPort,
                    dstPort = clientPort,
                    seq = serverSeq.get() and IpPacket.SEQ_MASK,
                    ack = clientNextSeq,
                    flags = IpPacket.RST or IpPacket.ACK,
                    payload = ByteArray(0)
                )
            )
            state = State.CLOSED
        }

        fun close() {
            synchronized(lock) { state = State.CLOSED }
            runCatching { conn?.close() }
            conn = null
        }
    }

    private enum class State { CONNECTING, ESTABLISHED, CLOSED }

    private fun formatIp(bytes: ByteArray): String =
        bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }

    fun stop() {
        stopped = true
        sessions.values.forEach { it.close() }
        sessions.clear()
        executor.shutdownNow()
    }
}
