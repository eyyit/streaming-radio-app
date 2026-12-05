package com.impostorlabs.streamingradio.net

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.CharacterCodingException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SafeHttpTest {
    private fun rejects(block: () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (_: IOException) {
        }
    }

    @Test fun validatesUrlsAndRejectsNonHttpsByDefault() {
        assertEquals("https", SafeHttp.checkedUrl("https://images.example/logo.jpg", false).protocol)
        listOf(
            "http://localhost:1234/a",
            "file:///private",
            "content://private/a",
            "https://user:secret@example.com/a",
            "https://example.com/a#fragment",
            "https:///missing-host",
            "https://example.com:0/a",
            "https://example.com:65536/a",
            "https://example.com/" + "a".repeat(8192)
        ).forEach { rejects { SafeHttp.checkedUrl(it, false) } }
    }

    @Test fun validatesRedirectsAndNeverDowngradesHttps() {
        val current = SafeHttp.checkedUrl("https://images.example/path/a", false)
        assertEquals(
            "https://images.example/next",
            SafeHttp.redirectTarget(current, "../next", false).toString()
        )
        assertEquals(
            "https://cdn.example/a",
            SafeHttp.redirectTarget(current, "https://cdn.example/a", false).toString()
        )
        listOf(
            "http://images.example/a",
            "file:///private",
            "content://private/a",
            "https://user:pass@images.example/a",
            "https://images.example/a#fragment"
        ).forEach { rejects { SafeHttp.redirectTarget(current, it, true) } }
    }

    @Test fun enforcesLengthHeaderAndStreamingByteLimits() {
        serve(listOf("HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n")) { url ->
            rejects { SafeHttp.getBytes(url, 3, "test", allowHttp = true) }
        }
        serve(listOf("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nfour")) { url ->
            rejects { SafeHttp.getBytes(url, 3, "test", allowHttp = true) }
        }
        serve(listOf("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nfour")) { url ->
            assertArrayEquals("four".toByteArray(), SafeHttp.getBytes(url, 4, "test", allowHttp = true))
        }
    }

    @Test fun followsRelativeRedirectAndBoundsRedirectLoops() {
        val redirect =
            "HTTP/1.1 302 Found\r\nLocation: /next\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        serve(
            listOf(
                redirect,
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
            )
        ) { url ->
            assertEquals("ok", SafeHttp.getText(url, 10, "test", allowHttp = true))
        }
        serve(List(6) { redirect }) { url ->
            rejects { SafeHttp.getText(url, 10, "test", allowHttp = true) }
        }
    }

    @Test fun handlesHeadFailureAndUtf8Bodies() {
        serve(listOf("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")) { url ->
            assertFalse(SafeHttp.headOk(url, "test", allowHttp = true))
        }
        serve(listOf("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\né")) { url ->
            assertEquals("é", SafeHttp.getText(url, 2, "test", allowHttp = true))
        }
    }

    @Test fun acceptsEmptyTextAndValidUnicodePlaylistWithoutRewritingIt() {
        listOf(
            "",
            "\uFEFF#EXTM3U\r\n#EXTINF:-1,Café 東京 \uD83C\uDFB5 \uFFFD\r\n" +
                "http://127.0.0.1/live\r\n"
        ).forEach { expected ->
            val bytes = expected.toByteArray(Charsets.UTF_8)
            serveBytes(listOf(okResponse(bytes))) { url ->
                assertEquals(
                    expected,
                    SafeHttp.getText(url, maxOf(1, bytes.size), "test", allowHttp = true)
                )
            }
        }
    }

    @Test fun rejectsMalformedRemotePlaylistUtf8InsteadOfReplacingBytes() {
        val prefix =
            "#EXTM3U\n#EXTINF:-1,Station\nhttp://127.0.0.1/live\n".toByteArray(Charsets.UTF_8)
        val malformedSequences = listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xc3.toByte(), 0x28),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xc3.toByte()),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()),
            byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x8e.toByte())
        )

        malformedSequences.forEach { malformed ->
            val bytes = prefix + malformed
            serveBytes(listOf(okResponse(bytes))) { url ->
                val failure = try {
                    SafeHttp.getText(url, bytes.size, "test", allowHttp = true)
                    null
                } catch (error: IOException) {
                    error
                }
                assertTrue(
                    "Malformed and truncated UTF-8 must fail decoding",
                    failure is CharacterCodingException
                )
            }
        }
    }

    @Test fun rejectsMalformedUtf8AfterFollowingARedirect() {
        val redirect = (
            "HTTP/1.1 302 Found\r\nLocation: /playlist.m3u\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val bytes = "#EXTM3U\n".toByteArray(Charsets.UTF_8) + byteArrayOf(0xff.toByte())
        serveBytes(listOf(redirect, okResponse(bytes))) { url ->
            val failure = try {
                SafeHttp.getText(url, bytes.size, "test", allowHttp = true)
                null
            } catch (error: IOException) {
                error
            }
            assertTrue(failure is CharacterCodingException)
        }
    }

    @Test fun binaryDownloadsDoNotApplyTextDecoding() {
        val bytes = byteArrayOf(0xff.toByte(), 0x80.toByte(), 0xc3.toByte())
        serveBytes(listOf(okResponse(bytes))) { url ->
            assertArrayEquals(
                bytes,
                SafeHttp.getBytes(url, bytes.size, "test", allowHttp = true)
            )
        }
    }

    @Test fun preservesServiceFailureStatusAndRetryAfter() {
        serve(
            listOf(
                "HTTP/1.1 503 Unavailable\r\nRetry-After: 2\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
            )
        ) { url ->
            val failure = try {
                SafeHttp.getText(url, 10, "test", allowHttp = true)
                null
            } catch (error: IOException) {
                error
            }
            assertTrue(
                "HTTP errors must preserve structured status",
                failure is SafeHttp.HttpStatusException
            )
            assertEquals(503, (failure as SafeHttp.HttpStatusException).statusCode)
            assertEquals(2L, failure.retryAfterSeconds)
        }
    }

    @Test fun artworkHeadDistinguishesMissingImageFromUnavailableService() {
        serve(listOf("HTTP/1.1 404 Missing\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")) { url ->
            assertFalse(SafeHttp.headExists(url, "test", allowHttp = true))
        }
        serve(listOf("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")) { url ->
            val failure = try {
                SafeHttp.headExists(url, "test", allowHttp = true)
                null
            } catch (error: IOException) {
                error
            }
            assertTrue(
                "Unavailable artwork service must not look like a missing image",
                failure is SafeHttp.HttpStatusException
            )
            assertEquals(503, (failure as SafeHttp.HttpStatusException).statusCode)
        }
    }

    @Test fun acceptsHttpDateRetryAdviceAndRejectsMalformedAdvice() {
        val date = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(5)
            .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        assertTrue(SafeHttp.retryAfterSeconds(date)!! in 240L..300L)
        assertNull(SafeHttp.retryAfterSeconds("-1"))
        assertNull(SafeHttp.retryAfterSeconds("not a date"))
        assertNull(SafeHttp.retryAfterSeconds(null))
    }

    @Test fun sharedWatchdogEnforcesDeadlineAndThreadInterrupt() {
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val accepted = AtomicReference<Socket?>()
            val stall = thread(name = "safe-http-stall-fixture", isDaemon = true) {
                try {
                    repeat(2) {
                        val socket = server.accept()
                        accepted.getAndSet(socket)?.close()
                    }
                } catch (_: IOException) {
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/stall"
                val timeoutError = try {
                    SafeHttp.getText(url, 64, "test", timeoutMs = 200, allowHttp = true)
                    null
                } catch (error: IOException) {
                    error
                }
                assertTrue(
                    "Expected SocketTimeoutException on stalled response, got $timeoutError",
                    timeoutError is java.net.SocketTimeoutException
                )

                val callerError = AtomicReference<Throwable?>()
                val caller = thread(name = "safe-http-interrupt-caller", isDaemon = true) {
                    try {
                        SafeHttp.getText(url, 64, "test", timeoutMs = 5000, allowHttp = true)
                    } catch (error: Throwable) {
                        callerError.set(error)
                    }
                }
                Thread.sleep(100)
                caller.interrupt()
                caller.join(2000)
                assertFalse("Interrupted caller should exit promptly", caller.isAlive)
                assertTrue(
                    "Expected CancellationException on interrupt, got ${callerError.get()}",
                    callerError.get() is java.util.concurrent.CancellationException
                )
            } finally {
                server.close()
                accepted.getAndSet(null)?.close()
                stall.join(1000)
            }
        }
    }

    private fun okResponse(bytes: ByteArray): ByteArray {
        val headers = (
            "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\n" +
                "Content-Type: audio/x-mpegurl\r\nConnection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        return headers + bytes
    }

    private fun serve(responses: List<String>, block: (String) -> Unit) {
        serveBytes(responses.map { it.toByteArray(Charsets.UTF_8) }, block)
    }

    private fun serveBytes(responses: List<ByteArray>, block: (String) -> Unit) {
        val error = AtomicReference<Throwable?>()
        val stopping = AtomicBoolean(false)
        val active = AtomicReference<Socket?>()
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val worker = thread(name = "safe-http-response-fixture", isDaemon = true) {
                try {
                    responses.forEach { response ->
                        server.accept().use { socket ->
                            active.set(socket)
                            try {
                                if (stopping.get()) return@use
                                socket.soTimeout = 5000
                                val reader = socket.getInputStream()
                                    .bufferedReader(Charsets.US_ASCII)
                                while (true) {
                                    val line = reader.readLine()
                                        ?: throw IOException("Missing request headers")
                                    if (line.isEmpty()) break
                                }
                                socket.getOutputStream().write(response)
                                socket.getOutputStream().flush()
                            } finally {
                                active.compareAndSet(socket, null)
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    if (!stopping.get()) error.set(failure)
                }
            }
            try {
                block("http://127.0.0.1:${server.localPort}/art")
            } finally {
                stopping.set(true)
                server.close()
                active.getAndSet(null)?.close()
                worker.join(2000)
                assertFalse("Fixture server still running", worker.isAlive)
                error.get()?.let { throw AssertionError("Fixture server failed", it) }
            }
        }
    }
}
