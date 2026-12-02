package com.impostorlabs.streamingradio.data

import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class StreamProbeTest {
    private class Connection(
        private val mime: String?,
        bytes: ByteArray,
        private val status: Int = 200,
        private val headers: Map<String, String> = emptyMap()
    ) : HttpURLConnection(URL("https://radio.test/live")) {
        var disconnected = false
        var closed = false
        var bodyRequests = 0
        val body = object : ByteArrayInputStream(bytes) {
            // Exercise prefixes split across individual socket reads.
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 1))

            override fun close() {
                closed = true
                super.close()
            }
        }

        override fun connect() = Unit
        override fun disconnect() {
            disconnected = true
        }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = mime
        override fun getInputStream(): ByteArrayInputStream {
            bodyRequests++
            return body
        }
        override fun getHeaderField(name: String?): String? = name?.let(headers::get)
    }

    private fun probe(connection: Connection): StreamHealthProbe.ProbeOutcome = runBlocking {
        StreamHealthProbe.check("https://radio.test/live") { connection }
    }

    @Test fun rejectsDeclaredHtmlAndJson() {
        listOf(
            "text/html; charset=UTF-8",
            "TEXT/HTML",
            "application/xhtml+xml",
            "application/json",
            "text/json",
            "application/problem+json"
        ).forEach { mime ->
            val connection = Connection(mime, byteArrayOf(1, 2, 3))
            assertEquals(mime, StreamHealthProbe.ProbeStatus.FAILED, probe(connection).result)
            assertTrue(connection.disconnected)
            assertEquals(0, connection.bodyRequests)
        }
    }

    @Test fun rejectsSniffedPagesEvenWithAudioMimeAndFragmentedReads() {
        listOf("\uFEFF \r\n<HTML>error", "\n<!DOCTYPE html>", " \t{\"error\":\"denied\"}")
            .forEach { body ->
                val connection = Connection("audio/mpeg", body.toByteArray())
                assertEquals(body, StreamHealthProbe.ProbeStatus.FAILED, probe(connection).result)
                assertTrue(connection.closed)
                assertTrue(connection.disconnected)
            }
    }

    @Test fun acceptsAudioUnknownBinaryAndHls() {
        listOf(
            "audio/mpeg" to byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0, 0),
            "application/octet-stream" to "fLaC".toByteArray(),
            "application/vnd.apple.mpegurl" to "#EXTM3U\n#EXTINF:5,\na.ts\n".toByteArray(),
            "text/plain" to "#EXTM3U\nhttps://radio.test/live\n".toByteArray()
        ).forEach { (mime, bytes) ->
            val connection = Connection(mime, bytes)
            assertEquals(mime, StreamHealthProbe.ProbeStatus.OK, probe(connection).result)
            assertTrue(connection.closed)
            assertTrue(connection.disconnected)
        }
    }

    @Test fun preservesHttpErrorsWithoutOpeningTheResponseBody() {
        val connection = Connection("audio/mpeg", byteArrayOf(1), 403)
        assertEquals(StreamHealthProbe.ProbeStatus.HTTP_ERROR, probe(connection).result)
        assertEquals(0, connection.bodyRequests)
        assertTrue(connection.disconnected)
    }

    @Test fun rejectsEmptyBodiesAndClosesTheSample() {
        val connection = Connection(null, byteArrayOf())
        assertEquals(StreamHealthProbe.ProbeStatus.FAILED, probe(connection).result)
        assertTrue(connection.closed)
        assertTrue(connection.disconnected)
    }

    @Test fun samplesAtMostOneKibibyteOfALiveEndpoint() {
        val connection = Connection(null, ByteArray(2048) { 0x55 })
        assertEquals(StreamHealthProbe.ProbeStatus.OK, probe(connection).result)
        assertEquals(1024, connection.body.available())
        assertEquals(1, connection.bodyRequests)
        assertEquals("GET", connection.requestMethod)
        assertEquals("0", connection.getRequestProperty("Icy-MetaData"))
        assertFalse(connection.instanceFollowRedirects)
        assertTrue(connection.connectTimeout in 1..8000)
        assertTrue(connection.readTimeout in 1..8000)
        assertTrue(connection.closed)
        assertTrue(connection.disconnected)
    }

    @Test fun boundsRedirectInspectionAndReleasesEveryConnection() = runBlocking {
        val connections = mutableListOf<Connection>()
        val outcome = StreamHealthProbe.check("https://radio.test/live") {
            Connection(
                null,
                byteArrayOf(),
                302,
                mapOf("Location" to "/live")
            ).also(connections::add)
        }
        assertEquals(StreamHealthProbe.ProbeStatus.FAILED, outcome.result)
        assertEquals(6, connections.size)
        assertTrue(connections.all { it.disconnected && it.bodyRequests == 0 })
    }

    @Test fun rejectsUnrecognizedTextInsteadOfTreatingItAsAudio() {
        val connection = Connection("text/plain", "Service unavailable".toByteArray())
        assertEquals(StreamHealthProbe.ProbeStatus.FAILED, probe(connection).result)
        assertTrue(connection.closed)
        assertTrue(connection.disconnected)
    }

    @Test fun safeHttpTotalDeadlineExpiresWhileResponseHeadersKeepArriving() {
        assertTransportDeadline()
    }

    @Test fun safeHttpHeadUsesTheSameTotalHeaderDeadline() {
        assertTransportDeadline(head = true)
    }

    @Test fun safeHttpTotalDeadlineExpiresWhileBodyBytesKeepArriving() {
        assertTransportDeadline(body = true)
    }

    @Test fun safeHttpRedirectDoesNotRestartTheTotalDeadline() {
        assertTransportDeadline(redirectDelayMillis = 1500L)
    }

    private fun assertTransportDeadline(
        body: Boolean = false,
        head: Boolean = false,
        redirectDelayMillis: Long = 0L
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val startedAt = AtomicLong()
        val elapsedMillis = AtomicLong()
        val timeoutMillis = if (redirectDelayMillis == 0L) 1000 else 2000
        val upperBoundMillis = if (redirectDelayMillis == 0L) 2500L else 3000L
        val fixture = TricklingResponse(completed, body, redirectDelayMillis)
        val client = thread(name = "safe-http-deadline-client", isDaemon = true) {
            startedAt.set(System.nanoTime())
            try {
                if (head) {
                    SafeHttp.headExists(
                        fixture.url,
                        "StreamProbeTest",
                        timeoutMs = timeoutMillis,
                        allowHttp = true
                    )
                } else {
                    download(fixture.url, timeoutMillis)
                }
            } catch (problem: Throwable) {
                failure.set(problem)
            } finally {
                elapsedMillis.set(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt.get())
                )
                completed.countDown()
            }
        }

        try {
            assertTrue(
                "The local server must start its trickling response",
                fixture.responseStarted.await(5, TimeUnit.SECONDS)
            )
            // An incomplete header receives another byte every 20 ms. A socket
            // inactivity timeout alone cannot enforce the total request budget.
            val alreadyElapsed =
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt.get())
            val waitMillis = (upperBoundMillis - alreadyElapsed).coerceAtLeast(0L)
            assertTrue(
                "SafeHttp must enforce its deadline before fixture shutdown",
                completed.await(waitMillis, TimeUnit.MILLISECONDS)
            )
            assertTrue(
                "The total deadline must produce a timeout",
                failure.get() is SocketTimeoutException
            )
            assertTrue(
                "The request exceeded its total budget and scheduling allowance",
                elapsedMillis.get() < upperBoundMillis
            )
            assertTrue("Exercise repeated transport reads", fixture.fragments.get() >= 2)
            assertEquals(
                if (redirectDelayMillis == 0L) 1 else 2,
                fixture.requests.get()
            )
            fixture.assertHealthy()
        } finally {
            try {
                fixture.close()
            } finally {
                client.join(2000)
                assertFalse("The request worker must not leak", client.isAlive)
            }
        }
    }

    @Test fun safeHttpThreadInterruptionDisconnectsTricklingHeaders() {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val interruptPreserved = AtomicBoolean(false)
        val fixture = TricklingResponse(completed)
        val client = thread(name = "safe-http-interrupted-client", isDaemon = true) {
            try {
                download(fixture.url, 8000)
            } catch (problem: Throwable) {
                failure.set(problem)
            } finally {
                interruptPreserved.set(Thread.currentThread().isInterrupted)
                completed.countDown()
            }
        }

        try {
            assertTrue(
                "The request must reach the header read before interruption",
                fixture.responseStarted.await(5, TimeUnit.SECONDS)
            )
            client.interrupt()
            assertTrue(
                "Interruption must release the request before its transport deadline",
                completed.await(2500, TimeUnit.MILLISECONDS)
            )
            assertTrue(failure.get() is CancellationException)
            assertTrue("SafeHttp must not consume the caller's interrupt", interruptPreserved.get())
            fixture.assertHealthy()
        } finally {
            try {
                fixture.close()
            } finally {
                client.join(2000)
                assertFalse("The interrupted request worker must not leak", client.isAlive)
            }
        }
    }

    @Test fun safeHttpCoroutineCancellationDisconnectsTricklingHeaders() = runBlocking {
        val completed = CountDownLatch(1)
        val fixture = TricklingResponse(completed)
        val client = launch(Dispatchers.IO) {
            try {
                runInterruptible {
                    download(fixture.url, 8000)
                }
            } finally {
                completed.countDown()
            }
        }

        try {
            assertTrue(
                "The coroutine must reach the header read before cancellation",
                fixture.responseStarted.await(5, TimeUnit.SECONDS)
            )
            client.cancel()
            assertTrue(
                "Coroutine cancellation must release the blocking transport promptly",
                completed.await(2500, TimeUnit.MILLISECONDS)
            )
            withTimeout(2500L) { client.join() }
            assertTrue(client.isCancelled)
            fixture.assertHealthy()
        } finally {
            try {
                fixture.close()
            } finally {
                withTimeout(2500L) { client.cancelAndJoin() }
            }
        }
    }

    private fun download(url: String, timeoutMillis: Int): ByteArray =
        SafeHttp.getBytes(
            url,
            maxBytes = 1_048_576,
            userAgent = "StreamProbeTest",
            timeoutMs = timeoutMillis,
            allowHttp = true
        )

    /**
     * A loopback-only peer. It never completes the selected response stage;
     * successful deadline/cancellation assertions happen before fixture cleanup.
     */
    private class TricklingResponse(
        private val requestCompleted: CountDownLatch,
        private val body: Boolean = false,
        private val redirectDelayMillis: Long = 0L
    ) : AutoCloseable {
        private val server = ServerSocket(
            0, 1, InetAddress.getByName("127.0.0.1")
        ).apply { soTimeout = 5000 }
        private val stop = CountDownLatch(1)
        private val active = AtomicReference<Socket?>()
        private val serverFailure = AtomicReference<Throwable?>()
        val responseStarted = CountDownLatch(1)
        val fragments = AtomicInteger()
        val requests = AtomicInteger()
        val url = "http://127.0.0.1:${server.localPort}/live"

        private val worker = thread(name = "slow-response-fixture", isDaemon = true) {
            try {
                if (redirectDelayMillis > 0L) {
                    acceptRequest { socket ->
                        if (!stop.await(redirectDelayMillis, TimeUnit.MILLISECONDS)) {
                            val redirect =
                                "HTTP/1.1 302 Found\r\nLocation: /next\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().write(
                                redirect.toByteArray(Charsets.US_ASCII)
                            )
                            socket.getOutputStream().flush()
                        }
                    }
                }
                if (stop.count == 0L) return@thread

                acceptRequest { socket ->
                    val output = socket.getOutputStream()
                    val initial = if (body) {
                        "HTTP/1.1 200 OK\r\nContent-Length: 1048576\r\n" +
                            "Connection: close\r\n\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nX-Trickle: "
                    }
                    output.write(initial.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    responseStarted.countDown()
                    while (!stop.await(20, TimeUnit.MILLISECONDS)) {
                        output.write('x'.code)
                        output.flush()
                        fragments.incrementAndGet()
                    }
                }
            } catch (problem: IOException) {
                // A client abort is expected only after the response has begun
                // and the request has actually completed.
                if (stop.count != 0L &&
                    (responseStarted.count != 0L ||
                        !requestCompleted.await(1, TimeUnit.SECONDS))
                ) {
                    serverFailure.set(problem)
                }
            } catch (problem: Throwable) {
                serverFailure.set(problem)
            } finally {
                active.getAndSet(null)?.close()
            }
        }

        private fun acceptRequest(respond: (Socket) -> Unit) {
            server.accept().use { socket ->
                active.set(socket)
                try {
                    if (stop.count == 0L) return@use
                    socket.soTimeout = 5000
                    socket.tcpNoDelay = true
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (true) {
                        val line = reader.readLine()
                            ?: throw IOException("Missing request headers")
                        if (line.isEmpty()) break
                    }
                    requests.incrementAndGet()
                    respond(socket)
                } finally {
                    active.compareAndSet(socket, null)
                }
            }
        }

        fun assertHealthy() {
            serverFailure.get()?.let { throw AssertionError("Response fixture failed", it) }
        }

        override fun close() {
            stop.countDown()
            server.close()
            active.getAndSet(null)?.close()
            worker.join(2000)
            assertFalse("The response fixture must not leak", worker.isAlive)
            assertHealthy()
        }
    }
}
