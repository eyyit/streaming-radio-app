package com.impostorlabs.streamingradio.data

import android.os.SystemClock

enum class QueuePlayMode(val storageKey: String, val label: String) {
    SAVED_ORDER("saved_order", "Saved order"),
    MOST_LISTENED("most_listened", "Most listened"),
    SHUFFLE("shuffle", "Shuffle");

    fun effective(mostListenedEnabled: Boolean): QueuePlayMode =
        when (this) {
            MOST_LISTENED -> if (mostListenedEnabled) this else SAVED_ORDER
            else -> this
        }

    fun next(mostListenedEnabled: Boolean): QueuePlayMode {
        val choices = available(mostListenedEnabled)
        val following = choices.indexOf(effective(mostListenedEnabled)) + 1
        return choices.getOrNull(following) ?: choices.first()
    }

    companion object {
        private val selectionCatalog = listOf(SAVED_ORDER, MOST_LISTENED, SHUFFLE)

        private val storedSelections = selectionCatalog.flatMap { choice ->
            listOf(choice.storageKey to choice, choice.name to choice)
        }.toMap()

        fun available(mostListenedEnabled: Boolean): List<QueuePlayMode> =
            selectionCatalog.filter { mostListenedEnabled || it != MOST_LISTENED }

        fun fromStorage(raw: String?): QueuePlayMode? =
            raw?.let { storedSelections[it] }
    }
}

enum class LibrarySortOrder(val label: String) {
    DEFAULT("Default"),
    NAME_ASC("Name (A–Z)"),
    MOST_PLAYED("Most played");

    companion object {
        private val selectionCatalog = listOf(DEFAULT, NAME_ASC, MOST_PLAYED)

        val LABELS: List<String>
            get() = selectionCatalog.map(LibrarySortOrder::label)

        fun at(index: Int): LibrarySortOrder =
            selectionCatalog.getOrNull(index) ?: selectionCatalog.first()
    }
}

/** Credits completed listening intervals of at least one second. */
class PlaybackDurationTracker(
    private val onAccumulated: (String, Long) -> Unit,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private data class Visit(val channel: String, val sinceMs: Long)

    private var currentVisit: Visit? = null

    @Synchronized
    fun update(stationId: String?): Boolean {
        val destination = stationId?.takeUnless(String::isBlank)
        val previous = currentVisit
        if (destination == previous?.channel) return false

        val timestamp = nowMs()
        currentVisit = destination?.let { Visit(it, timestamp) }

        return previous?.let {
            credit(it, (timestamp - it.sinceMs).coerceAtLeast(0L))
        } ?: false
    }

    @Synchronized
    fun checkpoint(): Boolean {
        val visit = currentVisit ?: return false
        val timestamp = nowMs()

        if (timestamp < visit.sinceMs) {
            currentVisit = visit.copy(sinceMs = timestamp)
            return false
        }

        val durationMs = timestamp - visit.sinceMs
        if (durationMs < MINIMUM_LISTENING_MS) return false

        currentVisit = visit.copy(sinceMs = timestamp)
        return credit(visit, durationMs)
    }

    fun stop(): Boolean = update(null)

    private fun credit(visit: Visit, durationMs: Long): Boolean {
        if (durationMs < MINIMUM_LISTENING_MS) return false
        onAccumulated(visit.channel, durationMs)
        return true
    }

    private companion object {
        const val MINIMUM_LISTENING_MS = 1_000L
    }
}
