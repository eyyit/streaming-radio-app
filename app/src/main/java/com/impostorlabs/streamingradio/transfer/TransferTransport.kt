package com.impostorlabs.streamingradio.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface TransferTransport {
    suspend fun request(method: String, url: String, body: String?, contentType: String): String
}

/** URLs originate solely from TransferConfig and fixed Google authentication endpoints. */
class UrlConnectionTransferTransport internal constructor(
    private val openConnection: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
) : TransferTransport {
    override suspend fun request(method: String, url: String, body: String?, contentType: String): String =
        try {
            withTimeout(15_000L) {
                suspendCancellableCoroutine { continuation ->
                    val connection = try {
                        openConnection(url)
                    } catch (error: Exception) {
                        continuation.resumeWithException(redactedTransferFailure(error))
                        return@suspendCancellableCoroutine
                    }
                    continuation.invokeOnCancellation { connection.disconnect() }
                    Thread({
                        var httpStatus: Int? = null
                        try {
                            if (!continuation.isActive) return@Thread
                            connection.apply {
                                // The Java URLConnection implementation does not accept PATCH.
                                requestMethod = if (method == "PATCH") "POST" else method
                                if (method == "PATCH") setRequestProperty("X-HTTP-Method-Override", "PATCH")
                                instanceFollowRedirects = false
                                connectTimeout = 10_000
                                readTimeout = 10_000
                                useCaches = false
                                setRequestProperty("Accept", "application/json")
                                setRequestProperty("Content-Type", contentType)
                            }
                            if (body != null) {
                                val bytes = body.toByteArray(Charsets.UTF_8)
                                connection.doOutput = true
                                connection.setFixedLengthStreamingMode(bytes.size)
                                connection.outputStream.use { it.write(bytes) }
                            }
                            val status = connection.responseCode
                            httpStatus = status
                            if (status !in 200..299) {
                                val retryable = status == 429 || status == 500 ||
                                    status == 502 || status == 503 || status == 504
                                throw TransferException(
                                    "Transfer request rejected",
                                    retryable = retryable,
                                    retryAfterMs = if (retryable) {
                                        parseTransferRetryAfterMs(connection.getHeaderField("Retry-After"))
                                    } else null,
                                    httpStatus = status,
                                )
                            }
                            // JSON escapes can expand an allowed one-MiB UTF-8 file sixfold.
                            val maximum = 8 * 1024 * 1024
                            if (connection.contentLengthLong > maximum) {
                                throw TransferException("Transfer response too large", httpStatus = status)
                            }
                            val output = ByteArrayOutputStream()
                            connection.inputStream.use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    if (!continuation.isActive) return@Thread
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > maximum) {
                                        throw TransferException("Transfer response too large", httpStatus = status)
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                            val text = Charsets.UTF_8.newDecoder()
                                .decode(ByteBuffer.wrap(output.toByteArray())).toString()
                            if (continuation.isActive) continuation.resume(text)
                        } catch (error: Exception) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(redactedTransferFailure(error, httpStatus))
                            }
                        } finally {
                            connection.disconnect()
                        }
                    }, "playlist-transfer").apply { isDaemon = true }.start()
                }
            }
        } catch (cancelled: CancellationException) {
            // Preserve caller cancellation; only this request's own timeout is retryable.
            currentCoroutineContext().ensureActive()
            if (cancelled is TimeoutCancellationException) {
                throw TransferException("Transfer request timed out", retryable = true)
            }
            throw cancelled
        }
}

/** Retain safe classification without attaching wire messages, URLs or exception causes. */
internal fun redactedTransferFailure(
    error: Exception,
    httpStatus: Int? = null,
): TransferException {
    if (error is TransferException) return error
    val retryable = error is IOException && error !is SSLException &&
        error !is ProtocolException && error !is CharacterCodingException
    return TransferException("Transfer request failed", retryable = retryable, httpStatus = httpStatus)
}

/** The polling client additionally caps this duration at its session's remaining lifetime. */
internal fun parseTransferRetryAfterMs(
    header: String?,
    now: Long = System.currentTimeMillis(),
): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.all { it in '0'..'9' }) {
        val seconds = value.toLongOrNull() ?: Long.MAX_VALUE
        return seconds.coerceAtMost(PhoneTransferClient.LIFETIME_MS / 1_000L) * 1_000L
    }
    return try {
        val retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
        val duration = if (retryAt <= now) {
            0L
        } else {
            try {
                Math.subtractExact(retryAt, now)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
        }
        duration.coerceAtMost(PhoneTransferClient.LIFETIME_MS)
    } catch (_: Exception) {
        null
    }
}
