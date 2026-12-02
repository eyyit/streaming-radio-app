package com.impostorlabs.streamingradio.playback

/** Chooses a collection and keeps its surviving queue entries in place. */
internal object CollectionQueue {
    fun stationScope(
        active: String,
        clickedParent: String?,
        explicitSelection: Boolean = false
    ): String {
        if (explicitSelection && clickedParent != null) return clickedParent
        if (active.isNotBlank()) return active
        return clickedParent ?: DEFAULT_SCOPE
    }

    fun <T> withSelected(members: List<T>, selected: T, key: (T) -> String): List<T> {
        val alreadyIncluded = members.any { key(it) == key(selected) }
        return if (alreadyIncluded) members else listOf(selected) + members
    }

    fun startIndex(ids: List<String>, current: String?): Int? =
        when (val choice = chooseStart(ids, current)) {
            StartChoice.Empty -> null
            StartChoice.First -> 0
            is StartChoice.Retained -> choice.position
        }

    /** Retains snapshot order, then adds unseen members in collection order. */
    fun reconcileSnapshot(snapshot: List<String>, currentMembers: List<String>): List<String> {
        val remaining = LinkedHashSet(currentMembers)
        return buildList {
            snapshot.forEach { stationId ->
                if (remaining.remove(stationId)) add(stationId)
            }
            addAll(remaining)
        }
    }

    private fun chooseStart(ids: List<String>, current: String?): StartChoice {
        if (ids.isEmpty()) return StartChoice.Empty
        if (current == null) return StartChoice.First

        ids.forEachIndexed { position, stationId ->
            if (stationId == current) return StartChoice.Retained(position)
        }
        return StartChoice.First
    }

    private sealed class StartChoice {
        object Empty : StartChoice()
        object First : StartChoice()
        data class Retained(val position: Int) : StartChoice()
    }

    private const val DEFAULT_SCOPE = "browse/library"
}
