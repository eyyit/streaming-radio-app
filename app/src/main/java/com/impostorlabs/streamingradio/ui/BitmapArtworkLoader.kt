package com.impostorlabs.streamingradio.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.google.common.net.InetAddresses
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.ArtworkAccessPolicy
import com.impostorlabs.streamingradio.playback.ArtworkContentProvider
import com.impostorlabs.streamingradio.playback.ArtworkDecodePlan
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.channels.SocketChannel
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loads artwork on the artwork worker and delivers it to the current view binding. */
object BitmapArtworkLoader {
    private const val MEMORY_BUDGET = 16 * 1024 * 1024
    private const val TRANSITION_DURATION_MS = CrossfadeArtworkDrawable.DEFAULT_DURATION_MS
    private const val NETWORK_TIMEOUT_MS = 8000
    private const val MAX_REDIRECTS = 5
    private const val CANCELLATION_POLL_MS = 10L
    private val redirectCodes = setOf(301, 302, 303, 307, 308)

    // Native DNS may ignore interrupts. Bound both live resolvers and queued work;
    // saturation fails closed instead of blocking an artwork worker or adding threads.
    private val resolverExecutor = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        SynchronousQueue<Runnable>(),
        { work -> Thread(work, "artwork-dns-resolver").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    /**
     * Source selection and presentation choices for one binding. A placeholder
     * does not count as a successful source result.
     */
    data class ArtworkRequest(
        val primary: Uri?,
        val fallback: Uri?,
        val placeholderResId: Int,
        val onResult: ((Boolean) -> Unit)? = null,
        val animate: Boolean = true,
        val slideDirection: Int = 0,
        val fallbackDrawable: Drawable? = null,
        val showFallbackWhileLoading: Boolean = true
    )

    private val memory = object : LruCache<String, Bitmap>(MEMORY_BUDGET) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.allocationByteCount
        }
    }
    private val bindings = BindingCoordinator()

    fun decodeBounded(
        bytes: ByteArray,
        maxEdgePx: Int = ArtworkAccessPolicy.MAX_DIMENSION
    ): Bitmap? {
        if (maxEdgePx <= 0) return null
        return try {
            val inspection = ArtworkDecodePlan.inspect(bytes) ?: return null
            inspection.decode(maxEdgePx, unscaledArgb = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Station and custom routes resolve the current image at read time. Even
     * their optional version parameters are hints, not immutable snapshots.
     * Bypass URI-only caching so replacement, generic selection and preference
     * changes are observed by reopening the provider on the artwork worker.
     * This check needs no Context or disk access, including for hasCachedImage.
     */
    private fun isMutableProviderAddress(address: Uri): Boolean {
        if (address.scheme != "content") return false
        val bucket = address.pathSegments.firstOrNull()
        if (bucket != "station" && bucket != "custom") return false
        val hasFileStamp = !address.getQueryParameter("m").isNullOrBlank() &&
            !address.getQueryParameter("s").isNullOrBlank()
        return !hasFileStamp
    }

    private fun rememberedBitmap(address: Uri): Bitmap? {
        val key = address.toString()
        if (isMutableProviderAddress(address)) {
            memory.remove(key)
            return null
        }
        val image = memory.get(key) ?: return null
        if (!image.isRecycled) return image
        memory.remove(key)
        return null
    }

    fun cachedImage(context: Context, uri: Uri?): Drawable? {
        if (uri == null || !mayRead(context, uri)) return null
        val image = rememberedBitmap(uri) ?: return null
        return FramedArtworkDrawable(context.resources, image)
    }

    fun hasCachedImage(uri: Uri?): Boolean =
        uri != null && rememberedBitmap(uri) != null

    private fun debugLoopbackAllowed(context: Context): Boolean =
        BuildConfig.DEBUG ||
            (context.applicationInfo.flags and ApplicationInfo.FLAG_TEST_ONLY) != 0

    private fun mayRead(context: Context, address: Uri): Boolean {
        val networkSource = address.scheme.equals("http", ignoreCase = true) ||
            address.scheme.equals("https", ignoreCase = true)
        if (networkSource) {
            try {
                SafeHttp.checkedUrl(
                    address.toString(),
                    allowHttp = debugLoopbackAllowed(context)
                )
            } catch (_: IOException) {
                return false
            }
        }

        val downloadedTrack = address.scheme == "content" &&
            address.authority == ArtworkContentProvider.providerAuthority(context) &&
            address.pathSegments.firstOrNull() == "track"
        if (!networkSource && !downloadedTrack) return true
        return AppPreferences.isOnlineArtworkEnabled(context)
    }

    internal suspend fun downloadPublicArtworkBytes(
        context: Context,
        address: String
    ): ByteArray = SafeHttp.getPublicArtworkBytes(
        raw = address,
        allowDebugLoopback = debugLoopbackAllowed(context)
    )

    internal suspend fun downloadPublicArtworkBytesReleasePath(
        address: String
    ): ByteArray = SafeHttp.getPublicArtworkBytes(
        raw = address,
        allowDebugLoopback = false
    )

    internal fun isPublicNetworkAddress(address: InetAddress): Boolean = isPublicAddress(address)

    /**
     * Filter resolved addresses to validated destinations. Because the outbound
     * socket is pinned strictly to the returned address, non-public records on a
     * dual-stack or DNS64 host do not block reaching a valid public address.
     */
    internal fun selectPinnedAddress(
        addresses: Array<InetAddress>,
        allowLoopback: Boolean = false
    ): InetAddress? = addresses.firstOrNull { address ->
        isPublicAddress(address) || (allowLoopback && address.isLoopbackAddress)
    }

    internal fun resolveAddressesWithDeadline(
        timeoutMs: Long,
        isCancelled: () -> Boolean,
        executor: Executor = resolverExecutor,
        lookup: () -> Array<InetAddress>
    ): Array<InetAddress> {
        if (timeoutMs <= 0L || isCancelled()) throw IOException("DNS resolution cancelled")
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val future = FutureTask<Array<InetAddress>>(lookup)
        try {
            executor.execute(future)
            while (true) {
                if (isCancelled()) throw IOException("DNS resolution cancelled")
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) throw SocketTimeoutException("DNS resolution deadline exceeded")
                val sliceMs = minOf(
                    CANCELLATION_POLL_MS,
                    ((remainingNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                )
                try {
                    return future.get(sliceMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Re-check cancellation and remaining deadline.
                }
            }
        } catch (failure: ExecutionException) {
            throw IOException("DNS resolution failed", failure.cause ?: failure)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("DNS resolution interrupted", interrupted)
        } catch (rejected: RejectedExecutionException) {
            throw IOException("DNS resolver busy", rejected)
        } finally {
            future.cancel(true)
        }
    }

    internal fun openPinnedHttpConnection(
        destination: URL,
        address: InetAddress,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): HttpURLConnection {
        val numericHost = address.hostAddress
            ?: throw IOException("Missing validated address")
        val pinnedHost = if (numericHost.contains(':')) "[$numericHost]" else numericHost
        val pinnedUrl = URL(
            destination.protocol,
            pinnedHost,
            destination.port,
            destination.file
        )
        val channel = pinnedUrl.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        channel.connectTimeout = connectTimeoutMs.coerceAtLeast(1)
        channel.readTimeout = readTimeoutMs.coerceAtLeast(1)
        channel.instanceFollowRedirects = false
        channel.useCaches = false
        channel.setRequestProperty("Host", destination.authority)
        if (channel is HttpsURLConnection) {
            val hostname = destination.host.removeSurrounding("[", "]").removeSuffix(".")
            val port = if (destination.port == -1) 443 else destination.port
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            channel.sslSocketFactory = PinnedTlsFactory(hostname, address, port)
            channel.hostnameVerifier = HostnameVerifier { _, session ->
                verifier.verify(hostname, session)
            }
        }
        return channel
    }

    private suspend fun readEncodedImage(context: Context, address: Uri): ByteArray? =
        when (address.scheme?.lowercase(Locale.ROOT)) {
            "http", "https" -> SafeHttp.getPublicArtworkBytes(
                raw = address.toString(),
                allowDebugLoopback = debugLoopbackAllowed(context)
            )
            "file", "content" -> context.contentResolver.openInputStream(address)?.use { input ->
                ArtworkAccessPolicy.readBounded(input)
            }
            else -> null
        }

    /**
     * The existing SafeHttp transport has no resolver hook. Keep its URL and
     * redirect rules, but connect to a validated numeric address so a second
     * hostname lookup cannot change the destination. This adapter is private
     * to artwork fetching and does not change SafeHttp's shared API.
     */
    private suspend fun SafeHttp.getPublicArtworkBytes(
        raw: String,
        allowDebugLoopback: Boolean
    ): ByteArray {
        val window = ArtworkRequestWindow(currentCoroutineContext())
        try {
            window.checkActive()
            var destination = checkedUrl(raw, allowHttp = allowDebugLoopback)

            for (redirectCount in 0..MAX_REDIRECTS) {
                window.checkActive()

                val hostname = destination.host.removeSurrounding("[", "]")
                if (hostname.contains('%')) throw IOException("Scoped artwork address denied")

                val addresses = window.resolve(hostname)
                window.checkActive()

                val pinnedAddress = selectPinnedAddress(
                    addresses,
                    allowLoopback = allowDebugLoopback
                ) ?: throw IOException("Non-public artwork address denied")

                // Cleartext is limited to explicitly enabled local test/debug servers.
                if (destination.protocol == "http" &&
                    (!allowDebugLoopback || !pinnedAddress.isLoopbackAddress)
                ) {
                    throw IOException("HTTPS required for remote artwork")
                }

                val channel = openPinnedRequest(destination, pinnedAddress, window)
                try {
                    val response = channel.responseCode
                    window.checkActive()

                    if (response in redirectCodes) {
                        if (redirectCount == MAX_REDIRECTS) {
                            throw IOException("Too many artwork redirects")
                        }
                        val location = channel.getHeaderField("Location")
                            ?: throw IOException("Missing artwork redirect target")
                        window.checkActive()
                        destination = redirectTarget(
                            destination,
                            location,
                            allowHttp = allowDebugLoopback
                        )
                    } else {
                        if (response !in 200..299) {
                            throw SafeHttp.HttpStatusException(
                                response,
                                retryAfterSeconds(channel.getHeaderField("Retry-After"))
                            )
                        }
                        val bytes = readNetworkBody(channel, window)
                        window.checkActive()
                        return bytes
                    }
                } finally {
                    window.release(channel)
                }
            }
            throw IOException("Too many artwork redirects")
        } catch (failure: Exception) {
            // Disconnect can surface as EOF or a generic transport failure.
            window.checkActive(failure)
            throw failure
        } finally {
            window.close()
        }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }

        val bytes = address.address
        fun octet(index: Int): Int = bytes[index].toInt() and 0xff

        if (bytes.size == 4) {
            return isPublicIpv4(octet(0), octet(1), octet(2))
        }

        if (bytes.size != 16) return false

        // RFC 6052 Well-Known NAT64 prefix 64:ff9b::/96 (used on IPv6-only
        // carrier networks with DNS64): validate the embedded IPv4 address.
        val isWellKnownNat64 =
            octet(0) == 0x00 && octet(1) == 0x64 &&
                octet(2) == 0xff && octet(3) == 0x9b &&
                (4..11).all { octet(it) == 0x00 }
        if (isWellKnownNat64) {
            return isPublicIpv4(octet(12), octet(13), octet(14))
        }

        if ((octet(0) and 0xe0) != 0x20) return false

        // Restrict IPv6 to global unicast, excluding special-purpose,
        // documentation and transition prefixes.
        return when {
            octet(0) == 0x20 && octet(1) == 0x01 && octet(2) < 2 -> false
            octet(0) == 0x20 && octet(1) == 0x01 &&
                octet(2) == 0x0d && octet(3) == 0xb8 -> false
            octet(0) == 0x20 && octet(1) == 0x02 -> false
            octet(0) == 0x3f && octet(1) == 0xff &&
                (octet(2) and 0xf0) == 0 -> false
            else -> true
        }
    }

    private fun isPublicIpv4(a: Int, b: Int, c: Int): Boolean = when {
        a == 0 || a == 10 || a == 127 || a >= 224 -> false
        a == 100 && b in 64..127 -> false
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 168 -> false
        a == 192 && b == 0 && (c == 0 || c == 2) -> false
        a == 192 && b == 88 && c == 99 -> false
        a == 198 && b in 18..19 -> false
        a == 198 && b == 51 && c == 100 -> false
        a == 203 && b == 0 && c == 113 -> false
        else -> true
    }

    private enum class StopReason {
        DEADLINE,
        CANCELLED
    }

    /**
     * One independent watchdog covers DNS, setup, headers and bodies across redirects.
     * A blocked artwork worker cannot delay cancellation or the whole-call deadline.
     * Each call owns its executor so disconnecting one transport cannot stall others.
     */
    private class ArtworkRequestWindow(private val caller: CoroutineContext) : AutoCloseable {
        private val endsAt =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(NETWORK_TIMEOUT_MS.toLong())
        private val activeConnection = AtomicReference<HttpURLConnection?>()
        private val activeResolution = AtomicReference<FutureTask<Array<InetAddress>>?>()
        private val stopped = AtomicReference<StopReason?>()
        private val executor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "artwork-http-watchdog").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
            setContinueExistingPeriodicTasksAfterShutdownPolicy(false)
        }
        private val deadlineTask = executor.schedule(
            { stop(StopReason.DEADLINE) },
            (endsAt - System.nanoTime()).coerceAtLeast(0L),
            TimeUnit.NANOSECONDS
        )
        private val cancellationTask = executor.scheduleWithFixedDelay(
            {
                if (!caller.isActive) stop(StopReason.CANCELLED)
            },
            0L,
            CANCELLATION_POLL_MS,
            TimeUnit.MILLISECONDS
        )

        fun checkActive(cause: Throwable? = null) {
            caller.ensureActive()
            if (stopped.get() == StopReason.DEADLINE || endsAt - System.nanoTime() <= 0L) {
                throw SocketTimeoutException("Artwork request deadline exceeded").apply {
                    if (cause != null) initCause(cause)
                }
            }
        }

        fun socketTimeoutMillis(): Int {
            checkActive()
            val remaining = endsAt - System.nanoTime()
            if (remaining <= 0L) throw SocketTimeoutException("Artwork request deadline exceeded")
            // Zero means unlimited: round the remaining time upward.
            return ((remaining + 999_999L) / 1_000_000L)
                .coerceIn(1L, NETWORK_TIMEOUT_MS.toLong())
                .toInt()
        }

        fun resolve(hostname: String): Array<InetAddress> {
            checkActive()
            val future = FutureTask<Array<InetAddress>> { InetAddress.getAllByName(hostname) }
            // Publish before submission so stop() can cancel even a queued task.
            activeResolution.set(future)
            try {
                checkActive()
                resolverExecutor.execute(future)
                val remainingMillis = socketTimeoutMillis().toLong()
                val addresses = future.get(remainingMillis, TimeUnit.MILLISECONDS)
                checkActive()
                return addresses
            } catch (timeout: TimeoutException) {
                checkActive(timeout)
                throw SocketTimeoutException("Artwork request deadline exceeded").apply {
                    initCause(timeout)
                }
            } catch (cancelled: CancellationException) {
                // Future cancellation from the watchdog must retain the caller's
                // cancellation or deadline semantics, rather than looking like DNS failure.
                checkActive(cancelled)
                throw IOException("Artwork DNS resolution cancelled", cancelled)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                checkActive(interrupted)
                throw IOException("Artwork DNS resolution interrupted", interrupted)
            } catch (failure: ExecutionException) {
                checkActive(failure)
                throw IOException("Artwork DNS resolution failed", failure.cause ?: failure)
            } catch (rejected: RejectedExecutionException) {
                checkActive(rejected)
                throw IOException("Artwork DNS resolver busy", rejected)
            } finally {
                activeResolution.compareAndSet(future, null)
                future.cancel(true)
            }
        }

        fun attach(connection: HttpURLConnection) {
            activeConnection.set(connection)
            // The caller releases even a connection published after stop() ran.
            checkActive()
        }

        fun release(connection: HttpURLConnection) {
            if (activeConnection.compareAndSet(connection, null)) {
                disconnect(connection)
            }
        }

        private fun stop(reason: StopReason) {
            if (stopped.compareAndSet(null, reason)) {
                // Release a waiting get() before potentially blocking transport cleanup.
                activeResolution.getAndSet(null)?.cancel(true)
                activeConnection.getAndSet(null)?.let(::disconnect)
            }
        }

        override fun close() {
            activeResolution.getAndSet(null)?.cancel(true)
            deadlineTask.cancel(false)
            cancellationTask.cancel(false)
            executor.shutdown()
            activeConnection.getAndSet(null)?.let(::disconnect)
        }

        private fun disconnect(connection: HttpURLConnection) {
            try {
                connection.disconnect()
            } catch (_: Exception) {
                // Cleanup must not replace the transport or cancellation failure.
            }
        }
    }

    private fun openPinnedRequest(
        destination: URL,
        address: InetAddress,
        window: ArtworkRequestWindow
    ): HttpURLConnection {
        val numericHost = address.hostAddress
            ?: throw IOException("Missing artwork address")
        val pinnedHost = if (numericHost.contains(':')) "[$numericHost]" else numericHost
        val pinnedUrl = URL(
            destination.protocol,
            pinnedHost,
            destination.port,
            destination.file
        )
        val channel = pinnedUrl.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            window.attach(channel)
            channel.connectTimeout = window.socketTimeoutMillis()
            channel.readTimeout = window.socketTimeoutMillis()
            channel.requestMethod = "GET"
            channel.instanceFollowRedirects = false
            channel.useCaches = false
            channel.setRequestProperty("User-Agent", StationCatalog.HTTP_AGENT)
            channel.setRequestProperty("Accept-Encoding", "identity")
            channel.setRequestProperty("Connection", "close")
            channel.setRequestProperty("Host", destination.authority)

            if (channel is HttpsURLConnection) {
                val hostname = destination.host.removeSurrounding("[", "]").removeSuffix(".")
                val port = if (destination.port == -1) 443 else destination.port
                val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
                channel.sslSocketFactory = PinnedTlsFactory(hostname, address, port)
                channel.hostnameVerifier = HostnameVerifier { _, session ->
                    verifier.verify(hostname, session)
                }
            }
            return channel
        } catch (failure: Exception) {
            window.release(channel)
            throw failure
        }
    }

    /**
     * HTTP connects to the numeric URL. TLS retains the logical hostname for
     * SNI, certificate verification and endpoint identification.
     */
    private class PinnedTlsFactory(
        private val hostname: String,
        private val address: InetAddress,
        private val port: Int
    ) : SSLSocketFactory() {
        private val delegate = SSLSocketFactory.getDefault() as SSLSocketFactory

        override fun getDefaultCipherSuites(): Array<String> =
            delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> =
            delegate.supportedCipherSuites

        override fun createSocket(
            socket: Socket,
            host: String,
            port: Int,
            autoClose: Boolean
        ): Socket {
            if (socket.inetAddress != address || socket.port != this.port || port != this.port) {
                throw IOException("Artwork TLS destination changed")
            }
            val tls = delegate.createSocket(socket, hostname, port, autoClose) as SSLSocket
            try {
                return PinnedSslSocket(tls, hostname)
            } catch (failure: Exception) {
                tls.close()
                throw failure
            }
        }

        // Only layering over the already pinned connection is supported.
        override fun createSocket(): Socket =
            throw IOException("Unpinned artwork TLS socket denied")

        override fun createSocket(host: String, port: Int): Socket =
            throw IOException("Unpinned artwork TLS socket denied")

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int
        ): Socket = throw IOException("Unpinned artwork TLS socket denied")

        override fun createSocket(host: InetAddress, port: Int): Socket =
            throw IOException("Unpinned artwork TLS socket denied")

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int
        ): Socket = throw IOException("Unpinned artwork TLS socket denied")
    }

    /**
     * Shields the pinned logical hostname from post-createSocket TLS extension
     * overrides (for example, Android's built-in OkHttp calling reflective
     * setHostname with the numeric pinned URL host) while delegating all socket
     * I/O and configuration to the underlying [SSLSocket].
     */
    private class PinnedSslSocket(
        private val delegate: SSLSocket,
        private val hostname: String
    ) : SSLSocket() {
        init {
            delegate.sslParameters = enforceTlsParameters(delegate.sslParameters)
        }

        private fun enforceTlsParameters(base: SSLParameters): SSLParameters = base.apply {
            endpointIdentificationAlgorithm = "HTTPS"
            if (!InetAddresses.isInetAddress(hostname)) {
                serverNames = listOf(SNIHostName(hostname))
            }
        }

        override fun getSSLParameters(): SSLParameters = delegate.sslParameters

        override fun setSSLParameters(params: SSLParameters) {
            delegate.sslParameters = enforceTlsParameters(params)
        }

        override fun startHandshake() {
            delegate.sslParameters = enforceTlsParameters(delegate.sslParameters)
            delegate.startHandshake()
        }

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun getEnabledCipherSuites(): Array<String> = delegate.enabledCipherSuites
        override fun setEnabledCipherSuites(suites: Array<String>) { delegate.enabledCipherSuites = suites }
        override fun getSupportedProtocols(): Array<String> = delegate.supportedProtocols
        override fun getEnabledProtocols(): Array<String> = delegate.enabledProtocols
        override fun setEnabledProtocols(protocols: Array<String>) { delegate.enabledProtocols = protocols }
        override fun getSession(): SSLSession = delegate.session
        override fun getHandshakeSession(): SSLSession? = delegate.handshakeSession
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) =
            delegate.addHandshakeCompletedListener(listener)
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) =
            delegate.removeHandshakeCompletedListener(listener)
        override fun setUseClientMode(mode: Boolean) { delegate.useClientMode = mode }
        override fun getUseClientMode(): Boolean = delegate.useClientMode
        override fun setNeedClientAuth(need: Boolean) { delegate.needClientAuth = need }
        override fun getNeedClientAuth(): Boolean = delegate.needClientAuth
        override fun setWantClientAuth(want: Boolean) { delegate.wantClientAuth = want }
        override fun getWantClientAuth(): Boolean = delegate.wantClientAuth
        override fun setEnableSessionCreation(flag: Boolean) { delegate.enableSessionCreation = flag }
        override fun getEnableSessionCreation(): Boolean = delegate.enableSessionCreation
        override fun getInputStream(): InputStream = delegate.inputStream
        override fun getOutputStream(): OutputStream = delegate.outputStream
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun isBound(): Boolean = delegate.isBound
        override fun isInputShutdown(): Boolean = delegate.isInputShutdown
        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()
        override fun getInetAddress(): InetAddress = delegate.inetAddress
        override fun getLocalAddress(): InetAddress = delegate.localAddress
        override fun getPort(): Int = delegate.port
        override fun getLocalPort(): Int = delegate.localPort
        override fun getRemoteSocketAddress(): SocketAddress = delegate.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress = delegate.localSocketAddress
        override fun getChannel(): SocketChannel? = delegate.channel
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
        override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)
        override fun getSoLinger(): Int = delegate.soLinger
        override fun setOOBInline(on: Boolean) { delegate.oobInline = on }
        override fun getOOBInline(): Boolean = delegate.oobInline
        override fun setSendBufferSize(size: Int) { delegate.sendBufferSize = size }
        override fun getSendBufferSize(): Int = delegate.sendBufferSize
        override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
        override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
        override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
        override fun getKeepAlive(): Boolean = delegate.keepAlive
        override fun setTrafficClass(tc: Int) { delegate.trafficClass = tc }
        override fun getTrafficClass(): Int = delegate.trafficClass
        override fun setReuseAddress(on: Boolean) { delegate.reuseAddress = on }
        override fun getReuseAddress(): Boolean = delegate.reuseAddress
        override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
            delegate.setPerformancePreferences(connectionTime, latency, bandwidth)
        override fun connect(endpoint: SocketAddress) =
            throw IOException("Pinned TLS socket is already connected")
        override fun connect(endpoint: SocketAddress, timeout: Int) =
            throw IOException("Pinned TLS socket is already connected")
        override fun bind(bindpoint: SocketAddress?) =
            throw IOException("Pinned TLS socket is already bound")
        override fun toString(): String = delegate.toString()
    }

    private suspend fun readNetworkBody(
        channel: HttpURLConnection,
        window: ArtworkRequestWindow
    ): ByteArray {
        window.checkActive()
        if (channel.contentLengthLong > ArtworkAccessPolicy.MAX_BYTES) {
            throw IOException("Artwork response too large")
        }
        val encoding = channel.getHeaderField("Content-Encoding")
        if (!encoding.isNullOrBlank() && !encoding.equals("identity", ignoreCase = true)) {
            throw IOException("Unsupported artwork content encoding")
        }

        return channel.inputStream.use { input ->
            val output = ByteArrayOutputStream(8192)
            val buffer = ByteArray(8192)
            while (true) {
                channel.readTimeout = window.socketTimeoutMillis()
                val count = input.read(buffer)
                window.checkActive()
                if (count < 0) break
                if (count > ArtworkAccessPolicy.MAX_BYTES - output.size()) {
                    throw IOException("Artwork response too large")
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private data class ResolvedBitmap(
        val bitmap: Bitmap?,
        val digest: String?,
        val reusedExisting: Boolean = false
    )

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private suspend fun resolveBitmap(
        context: Context,
        address: Uri,
        maxEdgePx: Int = ArtworkAccessPolicy.MAX_DIMENSION,
        cacheInMemory: Boolean = true
    ): Bitmap? = resolveBitmapWithDigest(
        context = context,
        address = address,
        maxEdgePx = maxEdgePx,
        cacheInMemory = cacheInMemory,
        existingDigest = null
    )?.bitmap

    private suspend fun resolveBitmapWithDigest(
        context: Context,
        address: Uri,
        maxEdgePx: Int = ArtworkAccessPolicy.MAX_DIMENSION,
        cacheInMemory: Boolean = true,
        existingDigest: String? = null
    ): ResolvedBitmap? {
        if (!mayRead(context, address)) return null
        val fullSize = maxEdgePx == ArtworkAccessPolicy.MAX_DIMENSION
        if (cacheInMemory && fullSize) {
            rememberedBitmap(address)?.let { return ResolvedBitmap(it, digest = null) }
        }

        val encoded = readEncodedImage(context, address) ?: return null
        currentCoroutineContext().ensureActive()
        val digest = if (isMutableProviderAddress(address)) sha256Hex(encoded) else null
        if (digest != null && digest == existingDigest) {
            return ResolvedBitmap(bitmap = null, digest = digest, reusedExisting = true)
        }

        val image = decodeBounded(encoded, maxEdgePx) ?: return null
        try {
            currentCoroutineContext().ensureActive()
            if (!mayRead(context, address)) {
                image.recycle()
                return null
            }
        } catch (cancelled: CancellationException) {
            image.recycle()
            throw cancelled
        }
        if (cacheInMemory && fullSize && !isMutableProviderAddress(address)) {
            memory.put(address.toString(), image)
        }
        return ResolvedBitmap(image, digest)
    }

    /** Provider access, downloads and pixel allocation all stay on the worker. */
    suspend fun loadStationPreview(
        context: Context,
        uri: Uri?,
        maxEdgePx: Int = ArtworkAccessPolicy.MAX_DIMENSION,
        cacheInMemory: Boolean = true
    ): Drawable? {
        if (uri == null) return null
        return withContext(ArtworkWorkScheduler.dispatcher) {
            currentCoroutineContext().ensureActive()
            try {
                val image = resolveBitmap(context, uri, maxEdgePx, cacheInMemory)
                    ?: return@withContext null
                FramedArtworkDrawable(context.resources, image)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    /**
     * Compatibility entry point for existing phone and automotive callers.
     * Binding behavior is implemented through the explicit request overload.
     */
    @MainThread
    fun into(
        scope: CoroutineScope,
        primary: Uri?,
        fallback: Uri?,
        placeholderResId: Int,
        target: ImageView,
        onResult: ((Boolean) -> Unit)? = null,
        animate: Boolean = true,
        slideDirection: Int = 0,
        fallbackDrawable: Drawable? = null,
        showFallbackWhileLoading: Boolean = true
    ) {
        into(
            scope = scope,
            request = ArtworkRequest(
                primary = primary,
                fallback = fallback,
                placeholderResId = placeholderResId,
                onResult = onResult,
                animate = animate,
                slideDirection = slideDirection,
                fallbackDrawable = fallbackDrawable,
                showFallbackWhileLoading = showFallbackWhileLoading
            ),
            target = target
        )
    }

    @MainThread
    fun into(scope: CoroutineScope, request: ArtworkRequest, target: ImageView) {
        bindings.bind(scope, request, target)
    }

    private data class RequestSignature(
        val primary: Uri?,
        val fallback: Uri?,
        val placeholderResId: Int,
        val fallbackKey: String?,
        val onlineArtworkEnabled: Boolean
    ) {
        val hasMutableSource: Boolean
            get() = (primary != null && isMutableProviderAddress(primary)) ||
                (fallback != null && isMutableProviderAddress(fallback))
    }

    private data class ResolvedDrawable(
        val drawable: Drawable,
        val digest: String?,
        val fromMutable: Boolean
    )

    private class Binding(
        val generation: Long,
        val signature: RequestSignature
    ) {
        @Volatile
        var job: Job? = null
        var completed: Boolean = false
        var suppliedImage: Boolean = false
        var displayedDrawable: Drawable? = null
        var displayedDigest: String? = null
        var displayedFromMutable: Boolean = false
    }

    /**
     * Main-thread ownership keeps delivery ordered without consuming caller-owned
     * ImageView tags. Identical in-flight or already-displayed requests avoid
     * redundant decodes and placeholder flashes while mutable provider URIs still
     * revalidate in place.
     */
    private class BindingCoordinator {
        private val currentBindings = WeakHashMap<ImageView, Binding>()
        private val sequence = AtomicLong()

        private fun owns(target: ImageView, binding: Binding): Boolean =
            currentBindings[target]?.generation == binding.generation

        fun bind(scope: CoroutineScope, request: ArtworkRequest, target: ImageView) {
            check(Looper.myLooper() == Looper.getMainLooper()) {
                "Artwork bindings must run on the main thread"
            }

            val context = target.context
            val signature = RequestSignature(
                primary = request.primary,
                fallback = request.fallback,
                placeholderResId = request.placeholderResId,
                fallbackKey = request.fallbackDrawable?.toString(),
                onlineArtworkEnabled = AppPreferences.isOnlineArtworkEnabled(context)
            )
            val previous = currentBindings[target]
            if (previous != null &&
                previous.signature == signature &&
                previous.job?.isActive == true &&
                request.onResult == null
            ) {
                return
            }

            val currentDrawable = CrossfadeArtworkDrawable.unwrap(target.drawable)
            val sameDisplayed = previous != null &&
                previous.signature == signature &&
                previous.completed &&
                currentDrawable != null &&
                representsSameImage(currentDrawable, previous.displayedDrawable) &&
                (currentDrawable !is BitmapDrawable || !currentDrawable.bitmap.isRecycled)

            if (sameDisplayed && (!signature.hasMutableSource || (!previous!!.displayedFromMutable && previous.suppliedImage))) {
                request.onResult?.invoke(previous!!.suppliedImage)
                return
            }

            val binding = Binding(sequence.incrementAndGet(), signature)
            currentBindings.put(target, binding)?.job?.cancel()

            val placeholder = request.fallbackDrawable ?:
                placeholderResource(context, request.placeholderResId)
            val primary = cachedImage(context, request.primary)
            if (primary != null) {
                deliverImmediately(target, binding, primary, request, suppliedImage = true)
                return
            }

            val fallback = cachedImage(context, request.fallback)
            if (request.primary == null && fallback != null) {
                deliverImmediately(target, binding, fallback, request, suppliedImage = true)
                return
            }
            if (request.primary == null && request.fallback == null) {
                deliverImmediately(target, binding, placeholder, request, suppliedImage = false)
                return
            }

            val retainDisplayed = sameDisplayed
            if (!retainDisplayed) {
                if (request.showFallbackWhileLoading || target.drawable == null) {
                    val interim = fallback ?: placeholder
                    if (interim != null && !representsSameImage(target.drawable, interim)) {
                        if (request.animate && target.drawable != null && target.isAttachedToWindow) {
                            display(target, interim, animate = true, slideDirection = 0)
                        } else {
                            resetPresentation(target)
                            target.setImageDrawable(interim)
                        }
                    } else if (interim == null) {
                        resetPresentation(target)
                        target.setImageDrawable(null)
                    }
                }
            }

            val previousDigest = if (retainDisplayed) previous?.displayedDigest else null
            val previousDrawable = if (retainDisplayed) currentDrawable else null

            val work = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
                val resolved = resolveSources(
                    context = context,
                    request = request,
                    target = target,
                    binding = binding,
                    previousDigest = previousDigest,
                    previousDrawable = previousDrawable
                )
                currentCoroutineContext().ensureActive()
                if (!owns(target, binding)) return@launch

                val image = resolved?.drawable
                val delivered = image ?: placeholder
                display(
                    target,
                    delivered,
                    request.animate && delivered != null && !representsSameImage(target.drawable, delivered),
                    request.slideDirection
                )
                binding.completed = true
                binding.suppliedImage = image != null
                binding.displayedDrawable = delivered
                binding.displayedDigest = resolved?.digest
                binding.displayedFromMutable = resolved?.fromMutable == true
                if (owns(target, binding)) request.onResult?.invoke(image != null)
            }
            binding.job = work
            work.invokeOnCompletion { binding.job = null }
            work.start()
        }

        private fun deliverImmediately(
            target: ImageView,
            binding: Binding,
            image: Drawable?,
            request: ArtworkRequest,
            suppliedImage: Boolean
        ) {
            if (!representsSameImage(target.drawable, image)) {
                if (request.animate && image != null && target.drawable != null && target.isAttachedToWindow) {
                    display(target, image, animate = true, slideDirection = request.slideDirection)
                } else {
                    resetPresentation(target)
                    target.setImageDrawable(image)
                }
            }
            binding.completed = true
            binding.suppliedImage = suppliedImage
            binding.displayedDrawable = image
            binding.displayedDigest = null
            binding.displayedFromMutable = false
            request.onResult?.invoke(suppliedImage)
        }

        private suspend fun loadSource(
            context: Context,
            uri: Uri?,
            previousDigest: String?,
            previousDrawable: Drawable?
        ): ResolvedDrawable? {
            if (uri == null) return null
            val mutable = isMutableProviderAddress(uri)
            return withContext(ArtworkWorkScheduler.dispatcher) {
                currentCoroutineContext().ensureActive()
                try {
                    val result = resolveBitmapWithDigest(
                        context = context,
                        address = uri,
                        existingDigest = previousDigest
                    ) ?: return@withContext null
                    if (result.reusedExisting && previousDrawable != null) {
                        ResolvedDrawable(previousDrawable, result.digest, fromMutable = mutable)
                    } else {
                        val bitmap = result.bitmap ?: return@withContext null
                        ResolvedDrawable(
                            FramedArtworkDrawable(context.resources, bitmap),
                            result.digest,
                            fromMutable = mutable
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    null
                }
            }
        }

        private suspend fun resolveSources(
            context: Context,
            request: ArtworkRequest,
            target: ImageView,
            binding: Binding,
            previousDigest: String?,
            previousDrawable: Drawable?
        ): ResolvedDrawable? {
            val primary = loadSource(context, request.primary, previousDigest, previousDrawable)
            currentCoroutineContext().ensureActive()
            if (!owns(target, binding)) return null
            if (primary != null) return primary

            val fallback = request.fallback
            if (fallback == null || fallback == request.primary) return null
            return loadSource(context, fallback, previousDigest, previousDrawable)
        }
    }

    private fun placeholderResource(context: Context, resourceId: Int): Drawable? {
        if (resourceId == 0) return null
        return try {
            ContextCompat.getDrawable(context, resourceId)
        } catch (_: Resources.NotFoundException) {
            null
        }
    }

    private fun resetPresentation(target: ImageView) {
        CrossfadeArtworkDrawable.cancelOn(target)
        target.animate().cancel()
        target.clearAnimation()
        target.alpha = 1f
        target.translationX = 0f
    }

    private fun representsSameImage(previous: Drawable?, next: Drawable?): Boolean {
        val prev = CrossfadeArtworkDrawable.unwrap(previous)
        val curr = CrossfadeArtworkDrawable.unwrap(next)
        if (prev === curr) return true
        if (prev is BitmapDrawable && curr is BitmapDrawable) {
            return prev.bitmap === curr.bitmap
        }
        return prev != null && curr != null && prev.javaClass == curr.javaClass && prev == curr
    }

    private fun display(
        target: ImageView,
        image: Drawable?,
        animate: Boolean,
        slideDirection: Int
    ) {
        if (representsSameImage(target.drawable, image)) return
        if (!animate || image == null || !target.isAttachedToWindow) {
            resetPresentation(target)
            target.setImageDrawable(image)
            return
        }
        target.animate().cancel()
        target.clearAnimation()
        target.alpha = 1f
        CrossfadeArtworkDrawable.transition(target, image, TRANSITION_DURATION_MS)
        if (slideDirection != 0 && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            val offset = maxOf(
                target.width * 0.08f,
                target.resources.displayMetrics.density * 24f
            )
            target.translationX = if (slideDirection > 0) offset else -offset
            target.animate()
                .translationX(0f)
                .setDuration(TRANSITION_DURATION_MS)
                .start()
        } else {
            target.translationX = 0f
        }
    }
}
