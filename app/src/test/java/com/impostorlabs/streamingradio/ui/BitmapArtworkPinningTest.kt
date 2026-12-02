package com.impostorlabs.streamingradio.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket

class BitmapArtworkPinningTest {

    @Test
    fun acceptsPublicNat64AndRejectsPrivateNat64AndLocalUseNat64() {
        // RFC 6052 Well-Known Prefix 64:ff9b::/96 wrapping public IPv4 93.184.216.34 & 1.1.1.1
        assertTrue(BitmapArtworkLoader.isPublicNetworkAddress(InetAddress.getByName("64:ff9b::5db8:d822")))
        assertTrue(BitmapArtworkLoader.isPublicNetworkAddress(InetAddress.getByName("64:ff9b::101:101")))

        // NAT64 wrapping private/loopback/link-local/CGNAT/multicast IPv4 must be rejected.
        val blockedNat64 = listOf(
            "64:ff9b::7f00:1",      // 127.0.0.1
            "64:ff9b::a00:1",       // 10.0.0.1
            "64:ff9b::c0a8:101",    // 192.168.1.1
            "64:ff9b::a9fe:a9fe",   // 169.254.169.254
            "64:ff9b::6440:1",      // 100.64.0.1
            "64:ff9b::ac10:1",      // 172.16.0.1
            "64:ff9b::0:0",         // 0.0.0.0
            "64:ff9b::e000:1",      // 224.0.0.1
            "64:ff9b:1::5db8:d822"  // RFC 8215 Local-Use NAT64 prefix
        )
        for (addr in blockedNat64) {
            assertFalse("Expected $addr to be rejected", BitmapArtworkLoader.isPublicNetworkAddress(InetAddress.getByName(addr)))
        }
    }

    @Test
    fun selectPinnedAddressFiltersToFirstValidPublicAddress() {
        val privateIpv4 = InetAddress.getByName("192.168.1.50")
        val loopback = InetAddress.getByName("127.0.0.1")
        val publicIpv4 = InetAddress.getByName("93.184.216.34")
        val publicNat64 = InetAddress.getByName("64:ff9b::5db8:d822")
        val privateNat64 = InetAddress.getByName("64:ff9b::7f00:1")

        // Mixed [private, public] picks the pinned public address instead of failing.
        assertEquals(
            publicIpv4,
            BitmapArtworkLoader.selectPinnedAddress(arrayOf(privateIpv4, publicIpv4), allowLoopback = false)
        )
        // Mixed [private NAT64, public NAT64] picks public NAT64.
        assertEquals(
            publicNat64,
            BitmapArtworkLoader.selectPinnedAddress(arrayOf(privateNat64, publicNat64), allowLoopback = false)
        )
        // All non-public returns null in release mode.
        assertNull(
            BitmapArtworkLoader.selectPinnedAddress(arrayOf(privateIpv4, loopback, privateNat64), allowLoopback = false)
        )
        // Debug loopback mode permits loopback when no public address precedes it.
        assertEquals(
            loopback,
            BitmapArtworkLoader.selectPinnedAddress(arrayOf(privateIpv4, loopback), allowLoopback = true)
        )
    }

    @Test
    fun pinnedHttpsConnectionSendsLogicalHostnameInTlsClientHelloSni() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val port = server.localPort
            val capturedSni = executor.submit<String?> {
                server.soTimeout = 5000
                server.accept().use { client ->
                    client.soTimeout = 5000
                    val buf = ByteArray(2048)
                    val read = client.getInputStream().read(buf)
                    extractTlsSni(buf, read)
                }
            }

            val conn = BitmapArtworkLoader.openPinnedHttpConnection(
                destination = URL("https://sni-unit.impostorlabs.test:$port/cover.jpg"),
                address = InetAddress.getByName("127.0.0.1"),
                connectTimeoutMs = 5000,
                readTimeoutMs = 5000
            ) as HttpsURLConnection
            try {
                // Unpinned 0-arg socket creation must remain denied.
                var unpinnedDenied = false
                try {
                    conn.sslSocketFactory.createSocket()
                } catch (_: IOException) {
                    unpinnedDenied = true
                }
                assertTrue("Unpinned TLS socket creation must be denied", unpinnedDenied)

                // Mirror Android OkHttp layering over an already-connected pinned TCP socket,
                // then attempt to clobber SNI/endpoint identification post-createSocket.
                Socket(InetAddress.getByName("127.0.0.1"), port).use { raw ->
                    val tls = conn.sslSocketFactory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
                    tls.sslParameters = tls.sslParameters.apply {
                        endpointIdentificationAlgorithm = ""
                        serverNames = emptyList()
                    }
                    assertEquals("HTTPS", tls.sslParameters.endpointIdentificationAlgorithm)
                    try {
                        tls.startHandshake()
                    } catch (_: IOException) {
                        // Expected: plain test socket closes immediately after capturing ClientHello.
                    }
                }
            } finally {
                conn.disconnect()
            }

            assertEquals("sni-unit.impostorlabs.test", capturedSni.get(5, TimeUnit.SECONDS))
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    private fun extractTlsSni(buf: ByteArray, length: Int): String? {
        if (length < 44 || (buf[0].toInt() and 0xff) != 0x16 || (buf[5].toInt() and 0xff) != 0x01) {
            return null
        }
        fun u16(offset: Int): Int =
            ((buf[offset].toInt() and 0xff) shl 8) or (buf[offset + 1].toInt() and 0xff)

        var pos = 9 + 2 + 32 // Handshake header (4) + record header (5) + version (2) + random (32)
        if (pos >= length) return null
        val sessionIdLen = buf[pos].toInt() and 0xff
        pos += 1 + sessionIdLen
        if (pos + 2 > length) return null
        val cipherSuitesLen = u16(pos)
        pos += 2 + cipherSuitesLen
        if (pos >= length) return null
        val compressionLen = buf[pos].toInt() and 0xff
        pos += 1 + compressionLen
        if (pos + 2 > length) return null
        val extensionsLen = u16(pos)
        pos += 2
        val end = minOf(length, pos + extensionsLen)
        while (pos + 4 <= end) {
            val extType = u16(pos)
            val extLen = u16(pos + 2)
            pos += 4
            if (pos + extLen > end) break
            if (extType == 0x0000 && extLen >= 2) {
                val listLen = u16(pos)
                var p = pos + 2
                val listEnd = minOf(pos + extLen, p + listLen)
                while (p + 3 <= listEnd) {
                    val nameType = buf[p].toInt() and 0xff
                    val nameLen = u16(p + 1)
                    p += 3
                    if (nameType == 0 && p + nameLen <= listEnd) {
                        return String(buf, p, nameLen, Charsets.US_ASCII)
                    }
                    p += nameLen
                }
            }
            pos += extLen
        }
        return null
    }
}
