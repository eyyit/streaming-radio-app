package com.impostorlabs.streamingradio.playback

import android.app.Instrumentation
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/**
 * On-device verification of Android's Conscrypt/OkHttp TLS SNI behavior over
 * IP-pinned HttpsURLConnection, NAT64 address filtering, and optional live
 * release-path HTTPS SNI fetch.
 */
object PinnedTlsSniRegression {
    fun run(instrumentation: Instrumentation, liveHttpsUrl: String? = null): String {
        val checks = mutableListOf<String>()

        // 1. Verify wire-level TLS ClientHello SNI on real Android HttpsURLConnection.
        val expectedHost = "sni-proof.impostorlabs.test"
        val observedSni = captureClientHelloSni(expectedHost)
        check(observedSni == expectedHost) {
            "Expected wire TLS SNI '$expectedHost' from Android HttpsURLConnection, got '$observedSni'"
        }
        checks += "wire-sni=$observedSni"

        // 2. Verify NAT64 RFC 6052 well-known prefix and mixed-record filtering on device.
        val publicNat64 = InetAddress.getByName("64:ff9b::5db8:d822")
        val privateNat64 = InetAddress.getByName("64:ff9b::7f00:1")
        val privateIpv4 = InetAddress.getByName("10.0.0.1")
        check(BitmapArtworkLoader.isPublicNetworkAddress(publicNat64)) {
            "Public NAT64 address must be accepted"
        }
        check(!BitmapArtworkLoader.isPublicNetworkAddress(privateNat64)) {
            "Loopback NAT64 address must be rejected"
        }
        val selected = BitmapArtworkLoader.selectPinnedAddress(
            arrayOf(privateIpv4, privateNat64, publicNat64),
            allowLoopback = false
        )
        check(selected == publicNat64) {
            "Expected selectPinnedAddress to select public NAT64 address, got $selected"
        }
        checks += "nat64-filter=ok"

        // 3. Optional live public HTTPS SNI fetch via exact release code path (allowDebugLoopback=false).
        val targetUrl = liveHttpsUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (targetUrl != null) {
            val bytes = runBlocking {
                BitmapArtworkLoader.downloadPublicArtworkBytesReleasePath(targetUrl)
            }
            check(bytes.isNotEmpty()) { "Expected non-empty HTTPS response from $targetUrl" }
            checks += "live-release-https=${bytes.size}B($targetUrl)"
        }

        return "PASS: PinnedTlsSniRegression (${checks.joinToString(", ")}, api=${android.os.Build.VERSION.SDK_INT})"
    }

    private fun captureClientHelloSni(logicalHost: String): String? {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val port = server.localPort
            val future = executor.submit<String?> {
                server.soTimeout = 5000
                server.accept().use { client ->
                    client.soTimeout = 5000
                    val buf = ByteArray(2048)
                    val read = client.getInputStream().read(buf)
                    extractTlsSni(buf, read)
                }
            }
            val conn = BitmapArtworkLoader.openPinnedHttpConnection(
                destination = URL("https://$logicalHost:$port/artwork.jpg"),
                address = InetAddress.getByName("127.0.0.1"),
                connectTimeoutMs = 5000,
                readTimeoutMs = 5000
            )
            try {
                try {
                    conn.connect()
                } catch (_: IOException) {
                    // Expected: plain socket closes immediately after capturing TLS ClientHello.
                }
            } finally {
                conn.disconnect()
            }
            return future.get(5, TimeUnit.SECONDS)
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

        var pos = 9 + 2 + 32
        if (pos >= length) return null
        pos += 1 + (buf[pos].toInt() and 0xff)
        if (pos + 2 > length) return null
        pos += 2 + u16(pos)
        if (pos >= length) return null
        pos += 1 + (buf[pos].toInt() and 0xff)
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
