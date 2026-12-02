package com.impostorlabs.streamingradio.playback

import kotlin.random.Random

/** Records playback choices without changing the collection's visible order. */
class StationTraversal(private val random: Random = Random.Default) {
    data class Snapshot(
        val history: List<String>,
        val cursor: Int,
        val remaining: List<String>,
        val pool: List<String>
    )

    private class Route(
        val played: MutableList<String> = mutableListOf(),
        var selectedIndex: Int = -1,
        val queued: MutableList<String> = mutableListOf(),
        var members: List<String> = emptyList()
    )

    private var route = Route()

    fun restore(state: Snapshot) {
        val savedTail = state.history.takeLast(HISTORY_LIMIT)
        val removedPrefix = state.history.size - savedTail.size
        val tailIndex = (state.cursor - removedPrefix)
            .coerceIn(-1, savedTail.lastIndex.coerceAtLeast(-1))

        route = Route(
            played = savedTail.toMutableList(),
            selectedIndex = when {
                savedTail.isEmpty() -> tailIndex
                tailIndex < 0 -> 0
                else -> tailIndex
            },
            queued = state.remaining.distinct().toMutableList(),
            members = state.pool.distinct()
        )
    }

    fun snapshot(): Snapshot {
        val activeRoute = route
        return Snapshot(
            history = activeRoute.played.toList(),
            cursor = activeRoute.selectedIndex,
            remaining = activeRoute.queued.toList(),
            pool = activeRoute.members.toList()
        )
    }

    fun observe(id: String) {
        val activeRoute = route
        if (activeRoute.played.getOrNull(activeRoute.selectedIndex) == id) return

        discardForwardVisits()
        activeRoute.played.add(id)
        activeRoute.selectedIndex = activeRoute.played.lastIndex
        activeRoute.queued.remove(id)

        if (activeRoute.played.size > HISTORY_LIMIT) {
            activeRoute.played.removeAt(0)
            activeRoute.selectedIndex--
        }
    }

    fun invalidateOrder() {
        route.queued.clear()
        route.members = emptyList()
    }

    fun next(ids: List<String>, current: String?): String? {
        val reservedId = peekNext(ids, current) ?: return null
        val forwardIndex = findForwardVisit(ids.toSet())

        when (forwardIndex) {
            null -> {
                route.selectedIndex = route.played.lastIndex
                route.queued.removeAt(0)
                observe(reservedId)
            }
            else -> route.selectedIndex = forwardIndex
        }

        return reservedId
    }

    /** Leaves the reserved choice queued until next consumes it. */
    fun peekNext(ids: List<String>, current: String?): String? {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) return null
        if (current != null) observe(current)

        val allowedIds = uniqueIds.toSet()
        val forwardIndex = findForwardVisit(allowedIds)
        if (forwardIndex != null) return route.played[forwardIndex]

        reserveChoices(uniqueIds, allowedIds, current)
        return route.queued.first()
    }

    fun peekPrevious(validIds: Set<String>, current: String?): String? {
        val selectedIndex = route.selectedIndex
        val currentIsRecorded =
            current == null || route.played.getOrNull(selectedIndex) == current
        val searchFrom = if (currentIsRecorded) selectedIndex - 1 else selectedIndex
        val backwardIndex = findBackwardVisit(validIds, searchFrom) ?: return null
        return route.played[backwardIndex]
    }

    fun previous(validIds: Set<String>, current: String?): String? {
        if (current != null) observe(current)
        val backwardIndex = findBackwardVisit(validIds, route.selectedIndex - 1)
            ?: return null

        route.selectedIndex = backwardIndex
        return route.played[backwardIndex]
    }

    private fun discardForwardVisits() {
        val firstDiscarded = route.selectedIndex + 1
        if (firstDiscarded >= route.played.size) return
        route.played.subList(firstDiscarded, route.played.size).clear()
    }

    private fun reserveChoices(
        uniqueIds: List<String>,
        allowedIds: Set<String>,
        playingId: String?
    ) {
        val activeRoute = route
        if (activeRoute.members.toSet() != allowedIds) {
            activeRoute.members = uniqueIds
            activeRoute.queued.clear()
            activeRoute.queued.addAll(
                uniqueIds.filter { candidate -> candidate != playingId }.shuffled(random)
            )
        }

        activeRoute.queued.retainAll(allowedIds)
        if (activeRoute.queued.isNotEmpty()) return

        activeRoute.queued.addAll(uniqueIds.shuffled(random))
        avoidImmediateRepeat(playingId)
    }

    private fun avoidImmediateRepeat(playingId: String?) {
        val choices = route.queued
        if (choices.size < 2 || choices[0] != playingId) return

        val repeatedId = choices[0]
        choices[0] = choices[1]
        choices[1] = repeatedId
    }

    private fun findForwardVisit(allowedIds: Set<String>): Int? {
        for (visitIndex in route.selectedIndex + 1..route.played.lastIndex) {
            if (route.played[visitIndex] in allowedIds) return visitIndex
        }
        return null
    }

    private fun findBackwardVisit(allowedIds: Set<String>, searchFrom: Int): Int? {
        for (visitIndex in searchFrom downTo 0) {
            if (route.played[visitIndex] in allowedIds) return visitIndex
        }
        return null
    }

    private companion object {
        const val HISTORY_LIMIT = 512
    }
}
