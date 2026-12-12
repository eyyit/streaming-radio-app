package com.impostorlabs.streamingradio.data

import android.content.Context
import com.impostorlabs.streamingradio.net.SafeHttp
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PlaylistCookieStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearCookies() {
        context.getSharedPreferences(PlaylistCookieStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun persistsSameOriginHttpsCookiesAndReplaysAcrossRestarts() {
        var nowMs = 1_700_000_000_000L
        val store = PlaylistCookieStore(context) { nowMs }
        val playlistUrl = "https://radio.example/playlist.m3u"

        assertNull(store.cookieHeaderFor(playlistUrl))
        store.storeFromHeaders(
            playlistUrl,
            listOf("sid=abc123def456; Path=/; Max-Age=3600; HttpOnly; Secure; SameSite=Lax")
        )

        assertEquals("sid=abc123def456", store.cookieHeaderFor(playlistUrl))
        assertEquals("sid=abc123def456", store.cookieHeaderFor("https://radio.example/other.m3u"))
        // Must never leak to another host or cleartext HTTP.
        assertNull(store.cookieHeaderFor("https://other.example/playlist.m3u"))
        assertNull(store.cookieHeaderFor("http://radio.example/playlist.m3u"))

        val reloaded = PlaylistCookieStore(context) { nowMs + 1_000L }
        assertEquals("sid=abc123def456", reloaded.cookieHeaderFor(playlistUrl))

        // Expires once Max-Age elapses.
        val afterExpiry = PlaylistCookieStore(context) { nowMs + 3_600_001L }
        assertNull(afterExpiry.cookieHeaderFor(playlistUrl))
    }

    @Test
    fun rejectsCrossDomainCookiesAndHonorsPathAndPruning() {
        val nowMs = 1_700_000_000_000L
        val store = PlaylistCookieStore(context) { nowMs }
        val url = "https://sub.radio.example/lists/main.m3u"

        store.storeFromHeaders(
            url,
            listOf(
                "broad=nope; Domain=radio.example; Path=/; Max-Age=3600",
                "scoped=yes; Path=/lists; Max-Age=3600"
            )
        )

        assertEquals("scoped=yes", store.cookieHeaderFor("https://sub.radio.example/lists/main.m3u"))
        assertEquals("scoped=yes", store.cookieHeaderFor("https://sub.radio.example/lists/alt.m3u"))
        assertNull(store.cookieHeaderFor("https://sub.radio.example/lists2/main.m3u"))
        assertNull(store.cookieHeaderFor("https://sub.radio.example/other.m3u"))

        store.pruneUnusedOrigins(emptyList())
        assertNull(store.cookieHeaderFor(url))
    }

    @Test
    fun safeHttpExchangeSendsCookieHeaderAndCapturesSetCookie() {
        val receivedCookie = AtomicReference<String?>()
        val capturedSetCookies = AtomicReference<List<String>>()

        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val worker = thread(name = "cookie-fixture", isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Cookie:", ignoreCase = true)) {
                            receivedCookie.set(line.substringAfter(':').trim())
                        }
                    }
                    val body = "#EXTM3U\n"
                    val resp = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Set-Cookie: sid=fresh98765432; Path=/; Max-Age=86400\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n" +
                            body
                        ).toByteArray(Charsets.US_ASCII)
                    socket.getOutputStream().write(resp)
                    socket.getOutputStream().flush()
                }
            }
            val result = SafeHttp.getTextWithCookies(
                url = "http://127.0.0.1:${server.localPort}/playlist.m3u",
                maxBytes = 1024,
                userAgent = "test",
                allowHttp = true,
                cookieHeaderProvider = { "sid=old12345678" },
                onSetCookies = { _, headers -> capturedSetCookies.set(headers) }
            )
            worker.join(2000)
            assertEquals("#EXTM3U\n", result)
            assertEquals("sid=old12345678", receivedCookie.get())
            assertEquals(
                listOf("sid=fresh98765432; Path=/; Max-Age=86400"),
                capturedSetCookies.get()
            )
        }
    }
}
