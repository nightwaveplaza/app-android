package one.plaza.nightwaveplaza.player

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline
import java.util.concurrent.CopyOnWriteArraySet

@UnstableApi
class LiveStreamWrapper(player: Player) : ForwardingPlayer(player) {
    val positionTracker = PositionTracker(player)
    private val listeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        listeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        super.removeListener(listener)
    }

    override fun play() {
        // Jump to live edge when resuming after pause to avoid stale buffered audio or BehindLiveWindowException
        if (playbackState == Player.STATE_READY && !playWhenReady) {
            super.seekToDefaultPosition()
        }
        super.play()
    }

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands()
            .buildUpon()
            .remove(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .remove(COMMAND_SEEK_BACK)
            .remove(COMMAND_SEEK_FORWARD)
            .remove(COMMAND_SEEK_TO_PREVIOUS)
            .remove(COMMAND_SEEK_TO_NEXT)
            .build()
    }

    // Report live until /status provides a track length so Media3 publishes PLAYBACK_POSITION_UNKNOWN
    override fun isCurrentMediaItemDynamic(): Boolean = !positionTracker.hasTrack
    override fun isCurrentMediaItemLive(): Boolean = !positionTracker.hasTrack

    override fun getContentDuration(): Long =
        if (positionTracker.hasTrack) positionTracker.length else C.TIME_UNSET
    override fun getDuration(): Long = contentDuration

    override fun getCurrentPosition(): Long = positionTracker.getCurrentPosition()
    override fun getContentPosition(): Long = positionTracker.getCurrentPosition()

    override fun getBufferedPosition(): Long =
        if (positionTracker.hasTrack) positionTracker.length else 0L
    override fun getTotalBufferedDuration(): Long =
        if (positionTracker.hasTrack) positionTracker.length else 0L

    override fun getCurrentTimeline(): Timeline {
        val originalTimeline = super.getCurrentTimeline()
        if (originalTimeline.isEmpty) return originalTimeline

        val hasTrack = positionTracker.hasTrack
        val durationUs = if (hasTrack) positionTracker.length * 1000L else C.TIME_UNSET

        return object : ForwardingTimeline(originalTimeline) {
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.durationUs = durationUs
                window.presentationStartTimeMs = C.TIME_UNSET
                window.windowStartTimeMs = C.TIME_UNSET
                window.positionInFirstPeriodUs = 0L
                window.isDynamic = !hasTrack
                if (hasTrack) {
                    window.liveConfiguration = null
                }
                window.isSeekable = false
                return window
            }
        }
    }

    fun notifyPositionAndDurationChanged() {
        val timeline = currentTimeline
        val pos = currentPosition
        val posInfo = Player.PositionInfo(
            null,
            currentMediaItemIndex,
            currentMediaItem,
            null,
            currentPeriodIndex,
            pos,
            pos,
            C.INDEX_UNSET,
            C.INDEX_UNSET
        )

        listeners.forEach { listener ->
            if (!timeline.isEmpty) {
                listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            listener.onPositionDiscontinuity(posInfo, posInfo, Player.DISCONTINUITY_REASON_INTERNAL)
        }
    }
}