package com.example.cfclean

import com.example.cfclean.data.ProxySubscriptionManager
import com.example.cfclean.vpn.client.ProxyConnections
import com.example.cfclean.vpn.net.IpPacket
import org.junit.Assert.*
import org.junit.Test

class ProxyAndPacketTest {

    @Test
    fun tcpPacketRoundTripPreservesFieldsAndPayload() {
        val srcIp = byteArrayOf(10, 0, 0, 2)
        val dstIp = byteArrayOf(1, 1, 1, 1)
        val payload = "GET / HTTP/1.1\r\n\r\n".toByteArray()

        val raw = IpPacket.buildTcp(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 45123,
            dstPort = 80,
            seq = 123456L,
            ack = 654321L,
            flags = IpPacket.PSH or IpPacket.ACK,
            payload = payload
        )

        assertEquals(IpPacket.PROTO_TCP, IpPacket.ipv4Protocol(raw))
        val parsed = IpPacket.parseTcp(raw)
        assertNotNull(parsed)
        assertArrayEquals(srcIp, parsed!!.srcIp)
        assertArrayEquals(dstIp, parsed.dstIp)
        assertEquals(45123, parsed.srcPort)
        assertEquals(80, parsed.dstPort)
        assertEquals(123456L, parsed.seq)
        assertEquals(654321L, parsed.ack)
        assertEquals(IpPacket.PSH or IpPacket.ACK, parsed.flags)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun udpPacketRoundTripPreservesPayload() {
        val srcIp = byteArrayOf(10, 0, 0, 2)
        val dstIp = byteArrayOf(1, 1, 1, 1)
        val dns = byteArrayOf(0x12, 0x34, 0x01, 0x00)
        val raw = IpPacket.buildUdp(srcIp, dstIp, 53000, 53, dns)

        assertEquals(IpPacket.PROTO_UDP, IpPacket.ipv4Protocol(raw))
        val parsed = IpPacket.parseUdp(raw)
        assertNotNull(parsed)
        assertEquals(53000, parsed!!.srcPort)
        assertEquals(53, parsed.dstPort)
        assertArrayEquals(dns, parsed.payload)
    }

    @Test
    fun vlessUriPreservesTransportSecurityAndHost() {
        val uri = "vless://11111111-1111-1111-1111-111111111111@104.16.0.1:443?type=ws&security=tls&sni=cdn.example.com&host=app.example.com&path=%2Fws%3Fed%3D2048#My%20Node"
        val node = ProxySubscriptionManager.parseSingleUri(uri)
        assertNotNull(node)
        assertEquals("ws", node!!.transport)
        assertEquals("tls", node.security)
        assertEquals("cdn.example.com", node.sni)
        assertEquals("app.example.com", node.hostHeader)
        assertEquals("/ws", node.path)
        assertEquals("My Node", node.name)
        assertNull(ProxyConnections.unsupportedReason(node))
    }

    @Test
    fun realityVlessIsFlaggedWithClearReason() {
        val uri = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?type=tcp&security=reality&sni=yahoo.com&pbk=abc#Reality"
        val node = ProxySubscriptionManager.parseSingleUri(uri)
        assertNotNull(node)
        assertEquals("reality", node!!.security)
        assertNotNull(ProxyConnections.unsupportedReason(node))
    }
}
