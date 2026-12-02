package com.impostorlabs.streamingradio.playback

import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/** Independent bounded workers for discovery, visible decoding and track lookup. */
object ArtworkWorkScheduler {
    val networkDispatcher: ExecutorCoroutineDispatcher =
        artworkWorker("station-artwork-network", ::setArtworkThreadPriority)

    val decodeDispatcher: ExecutorCoroutineDispatcher =
        artworkWorker("station-artwork-decode", ::setArtworkThreadPriority)

    val trackDispatcher: ExecutorCoroutineDispatcher =
        artworkWorker("track-artwork", ::setArtworkThreadPriority)

    /**
     * Existing view callers use the decoding lane. A discovery context remains
     * on the network lane even when a nested legacy helper uses dispatcher.
     */
    val dispatcher: ExecutorCoroutineDispatcher =
        ArtworkLaneDispatcher(decodeDispatcher, networkDispatcher)

    internal val networkContext: CoroutineContext =
        dispatcher + ArtworkLane(network = true)
}

private class ArtworkLane(
    val network: Boolean
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ArtworkLane>
}

private class ArtworkLaneDispatcher(
    private val decoding: ExecutorCoroutineDispatcher,
    private val discovery: ExecutorCoroutineDispatcher
) : ExecutorCoroutineDispatcher() {
    override val executor: Executor
        get() = decoding.executor

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val destination = if (context[ArtworkLane]?.network == true) {
            discovery
        } else {
            decoding
        }
        destination.dispatch(context, block)
    }

    override fun close() {
        decoding.close()
        discovery.close()
    }
}

private fun setArtworkThreadPriority() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
}

/** Applies the initialization hook once on each worker thread before queue processing. */
internal fun artworkWorker(
    name: String,
    backgroundPriority: () -> Unit = {}
): ExecutorCoroutineDispatcher =
    ArtworkWorkerConfiguration(
        threadName = name,
        initializeThread = backgroundPriority
    ).createDispatcher()

private class ArtworkWorkerConfiguration(
    val threadName: String,
    val initializeThread: () -> Unit,
    val daemon: Boolean = true,
    val javaPriority: Int = Thread.MIN_PRIORITY
) {
    fun createDispatcher(): ExecutorCoroutineDispatcher {
        val factory = ArtworkThreadFactory(this)
        val executor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(MAX_QUEUED_TASKS),
            factory,
            ThreadPoolExecutor.AbortPolicy()
        )
        // Coroutine dispatchers cancel rejected jobs and dispatch their cleanup.
        // Never run rejected network or bitmap work inline on the calling thread.
        return executor.asCoroutineDispatcher()
    }

    companion object {
        private const val MAX_QUEUED_TASKS = 128
    }
}

private class ArtworkThreadFactory(
    private val configuration: ArtworkWorkerConfiguration
) : ThreadFactory {
    override fun newThread(task: Runnable): Thread {
        val initializedTask = Runnable {
            configuration.initializeThread()
            task.run()
        }
        val thread = Thread(initializedTask, configuration.threadName)
        thread.isDaemon = configuration.daemon
        thread.priority = configuration.javaPriority
        return thread
    }
}
