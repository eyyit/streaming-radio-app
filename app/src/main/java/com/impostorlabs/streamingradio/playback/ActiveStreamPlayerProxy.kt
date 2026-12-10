package com.impostorlabs.streamingradio.playback

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.data.RadioStation

/** Applies station selections while retaining a usable live source whenever possible. */
@UnstableApi
class ActiveStreamPlayerProxy(player: Player) : ForwardingPlayer(player) {
    private val playback = player

    var stationNavigation: ((Int) -> Boolean)? = null
    var onSeekNext: (() -> Boolean)? = null
    var onSeekPrevious: (() -> Boolean)? = null
    var onExplicitStationSelect: ((MediaItem) -> Unit)? = null
    var canNavigate: (() -> Boolean)? = null

    private enum class Direction(val step: Int, val commands: IntArray) {
        NEXT(
            1,
            intArrayOf(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
            )
        ),
        PREVIOUS(
            -1,
            intArrayOf(
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
            )
        )
    }

    private sealed interface SelectionPlan {
        data object Replace : SelectionPlan
        data object Retain : SelectionPlan

        data class Reframe(
            val oldIndex: Int,
            val oldSize: Int,
            val leading: List<MediaItem>,
            val trailing: List<MediaItem>
        ) : SelectionPlan
    }

    override fun getAvailableCommands(): Player.Commands {
        val commands = super.getAvailableCommands().buildUpon()
        commands.remove(Player.COMMAND_SET_SHUFFLE_MODE)
        commands.remove(Player.COMMAND_SET_REPEAT_MODE)

        for (direction in Direction.entries) {
            for (command in direction.commands) {
                if (canTravel(direction)) {
                    commands.add(command)
                } else {
                    commands.remove(command)
                }
            }
        }
        return commands.build()
    }

    override fun isCommandAvailable(command: Int): Boolean =
        getAvailableCommands().contains(command)

    override fun hasNextMediaItem(): Boolean = canTravel(Direction.NEXT)

    override fun hasPreviousMediaItem(): Boolean = canTravel(Direction.PREVIOUS)

    /** The station traversal policy supplies the queue's ordering. */
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        playback.shuffleModeEnabled = false
    }

    /** Live radio stations never loop a single item on Next/Previous. */
    override fun setRepeatMode(repeatMode: Int) {
        playback.repeatMode = Player.REPEAT_MODE_OFF
    }

    override fun setMediaItem(mediaItem: MediaItem) {
        applySelection(listOf(mediaItem), 0) {
            super.setMediaItem(mediaItem)
        }
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        applySelection(listOf(mediaItem), 0) {
            super.setMediaItem(mediaItem, startPositionMs)
        }
    }

    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
        applySelection(listOf(mediaItem), 0) {
            super.setMediaItem(mediaItem, resetPosition)
        }
    }

    override fun setMediaItems(mediaItems: List<MediaItem>) {
        applySelection(mediaItems, 0) {
            super.setMediaItems(mediaItems)
        }
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        val destination = if (resetPosition) 0 else indexForRetainedPosition(mediaItems)
        applySelection(mediaItems, destination) {
            super.setMediaItems(mediaItems, resetPosition)
        }
    }

    override fun setMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ) {
        val destination = when (startIndex) {
            C.INDEX_UNSET -> indexForRetainedPosition(mediaItems)
            else -> startIndex
        }
        applySelection(mediaItems, destination) {
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }
    }

    override fun play() {
        prepareIfIdleOrEnded()
        super.play()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            prepareIfIdleOrEnded()
        }
        super.setPlayWhenReady(playWhenReady)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        announceSelection(mediaItemIndex)
        playback.seekTo(mediaItemIndex, positionMs)
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        announceSelection(mediaItemIndex)
        playback.seekToDefaultPosition(mediaItemIndex)
    }

    override fun seekToNext() {
        travel(Direction.NEXT)
    }

    override fun seekToNextMediaItem() {
        travel(Direction.NEXT)
    }

    override fun seekToPrevious() {
        travel(Direction.PREVIOUS)
    }

    override fun seekToPreviousMediaItem() {
        travel(Direction.PREVIOUS)
    }

    private fun indexForRetainedPosition(items: List<MediaItem>): Int =
        playback.currentMediaItemIndex.takeIf(items.indices::contains) ?: 0

    private fun applySelection(
        items: List<MediaItem>,
        destination: Int,
        replace: () -> Unit
    ) {
        val requested = items.getOrNull(destination)
        if (requested == null) {
            replace()
            return
        }

        onExplicitStationSelect?.invoke(requested)

        when (val plan = planSelection(items, destination)) {
            SelectionPlan.Replace -> replace()
            SelectionPlan.Retain -> Unit
            is SelectionPlan.Reframe -> reframeQueue(plan)
        }
    }

    private fun planSelection(
        items: List<MediaItem>,
        destination: Int
    ): SelectionPlan {
        val activeChannel = RadioStation.parseChannelId(playback.currentMediaItem?.mediaId)
            ?: return SelectionPlan.Replace
        val requestedChannel = RadioStation.parseChannelId(items[destination].mediaId)

        if (requestedChannel != activeChannel || playback.playerError != null) {
            return SelectionPlan.Replace
        }

        when (playback.playbackState) {
            Player.STATE_READY, Player.STATE_BUFFERING -> Unit
            else -> return SelectionPlan.Replace
        }

        val activeIndex = playback.currentMediaItemIndex
        val queueSize = playback.mediaItemCount
        if (activeIndex !in 0 until queueSize) return SelectionPlan.Replace

        val neighborsMatch = activeIndex == destination &&
            queueSize == items.size &&
            items.withIndex().all { (index, item) ->
                index == destination || playback.getMediaItemAt(index) == item
            }

        return if (neighborsMatch) {
            SelectionPlan.Retain
        } else {
            SelectionPlan.Reframe(
                oldIndex = activeIndex,
                oldSize = queueSize,
                leading = items.take(destination),
                trailing = items.drop(destination + 1)
            )
        }
    }

    private fun reframeQueue(plan: SelectionPlan.Reframe) {
        // Remove neighbors around the retained source before inserting the new ones.
        val followingIndex = plan.oldIndex + 1
        if (followingIndex < plan.oldSize) {
            playback.removeMediaItems(followingIndex, plan.oldSize)
        }
        if (plan.oldIndex > 0) {
            playback.removeMediaItems(0, plan.oldIndex)
        }
        if (plan.leading.isNotEmpty()) {
            playback.addMediaItems(0, plan.leading)
        }
        if (plan.trailing.isNotEmpty()) {
            playback.addMediaItems(plan.leading.size + 1, plan.trailing)
        }
    }

    private fun navigationHook(direction: Direction): (() -> Boolean)? =
        when (direction) {
            Direction.NEXT -> onSeekNext
            Direction.PREVIOUS -> onSeekPrevious
        }

    private fun canTravel(direction: Direction): Boolean {
        if (canNavigate?.invoke() == false) return false
        return navigationHook(direction) != null ||
            stationNavigation != null ||
            (playback.mediaItemCount > 1 &&
                playback.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
    }

    private fun travel(direction: Direction) {
        if (!canTravel(direction)) return

        val handled = navigationHook(direction)?.invoke() == true ||
            stationNavigation?.invoke(direction.step) == true
        if (handled) {
            prepareIfRequested()
            return
        }

        val queueSize = playback.mediaItemCount
        if (queueSize <= 1 ||
            !playback.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        ) {
            return
        }

        val origin = playback.currentMediaItemIndex
        val destination = when (direction) {
            Direction.NEXT -> if (origin in 0 until queueSize - 1) origin + 1 else 0
            Direction.PREVIOUS -> if (origin in 1 until queueSize) origin - 1 else queueSize - 1
        }

        announceSelection(destination)
        playback.seekToDefaultPosition(destination)
        prepareIfRequested()
    }

    private fun announceSelection(index: Int) {
        if (index in 0 until playback.mediaItemCount) {
            onExplicitStationSelect?.invoke(playback.getMediaItemAt(index))
        }
    }

    private fun prepareIfIdleOrEnded() {
        if (playback.mediaItemCount <= 0) return
        when (playback.playbackState) {
            Player.STATE_IDLE, Player.STATE_ENDED -> playback.prepare()
            Player.STATE_BUFFERING, Player.STATE_READY -> Unit
        }
    }

    private fun prepareIfRequested() {
        if (!playback.playWhenReady) return
        prepareIfIdleOrEnded()
    }
}
