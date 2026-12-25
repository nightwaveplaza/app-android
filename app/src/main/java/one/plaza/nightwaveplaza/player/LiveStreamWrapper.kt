package one.plaza.nightwaveplaza.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@UnstableApi
class LiveStreamWrapper(
    player: Player,
    private val context: Context
) : ForwardingSimpleBasePlayer(player) {
    val positionTracker = PositionTracker(player)

    private var isReconnecting = false
    private var suppressedError: PlaybackException? = null
    private var pendingTrackSyncDiscontinuity = false

    private val currentPositionSupplier = PositionSupplier { positionTracker.getCurrentPosition() }
    private val bufferedPositionSupplier = PositionSupplier {
        if (positionTracker.hasTrack) positionTracker.length else 0L
    }
    private val totalBufferedDurationSupplier = PositionSupplier {
        if (positionTracker.hasTrack) positionTracker.length else 0L
    }

    // Mask idle/ended/error as buffering during reconnect so the notification keeps
    // its spinner and MediaSessionService stays in the foreground
    fun setReconnecting(reconnecting: Boolean, suppressCurrentError: Boolean = false) {
        val nextSuppressedError = when {
            reconnecting -> null
            suppressCurrentError && isReconnecting -> player.playerError
            else -> null
        }
        if (isReconnecting == reconnecting && suppressedError === nextSuppressedError) return
        isReconnecting = reconnecting
        suppressedError = nextSuppressedError
        invalidateState()
    }

    fun notifyPositionAndDurationChanged() {
        pendingTrackSyncDiscontinuity = true
        invalidateState()
    }

    override fun getState(): State {
        val superState = super.getState()
        // SimpleBasePlayer.State rejects STATE_BUFFERING on an empty timeline and isLoading on idle/ended
        val maskReconnecting = isReconnecting && !superState.timeline.isEmpty
        val playbackState = if (maskReconnecting &&
            (superState.playbackState == STATE_IDLE || superState.playbackState == STATE_ENDED)
        ) {
            STATE_BUFFERING
        } else {
            superState.playbackState
        }
        val playerError = effectivePlayerError(superState.playerError)
        val isLoading = if (maskReconnecting) true else superState.isLoading
        val wrappedTimeline = wrapTimeline(superState.timeline)

        val builder = superState.buildUpon()
            .setAvailableCommands(stripSeekCommands(superState.availableCommands))
            .setPlaybackState(playbackState)
            .setPlayerError(playerError)
            .setIsLoading(isLoading)
            .setPlaylist(wrappedTimeline, superState.currentTracks, superState.currentMetadata)
            .setContentPositionMs(currentPositionSupplier)
            .setContentBufferedPositionMs(bufferedPositionSupplier)
            .setTotalBufferedDurationMs(totalBufferedDurationSupplier)

        // Replace raw HLS discontinuity positions with the tracked song position
        if (pendingTrackSyncDiscontinuity) {
            pendingTrackSyncDiscontinuity = false
            builder.setPositionDiscontinuity(
                DISCONTINUITY_REASON_INTERNAL,
                positionTracker.getCurrentPosition()
            )
        } else if (superState.hasPositionDiscontinuity) {
            builder.setPositionDiscontinuity(
                superState.positionDiscontinuityReason,
                positionTracker.getCurrentPosition()
            )
        }

        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) {
            val rawState = player.playbackState
            if (player.currentMediaItem == null || rawState == STATE_ENDED) {
                player.setMediaItem(PlazaMediaLibrary.createLiveStreamItem(context))
                player.prepare()
            } else if (rawState == STATE_IDLE) {
                player.prepare()
            } else if (rawState == STATE_READY && !player.playWhenReady) {
                // Jump to live edge when resuming after pause to avoid stale buffered audio or BehindLiveWindowException
                player.seekToDefaultPosition()
            }
        }
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    override fun handleStop(): ListenableFuture<*> {
        // Pause before stop so playWhenReady becomes false and reconnect cannot resume playback
        player.pause()
        player.stop()
        // An empty timeline keeps late notification updates from undoing a dismissal
        player.clearMediaItems()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<*> {
        // Avoid restarting the live stream when tapping the already-active station item
        val isSingleLiveItem =
            mediaItems.size == 1 && mediaItems[0].mediaId == PlazaMediaLibrary.LIVE_STREAM_ID
        val isSameStreamActive =
            player.currentMediaItem?.mediaId == PlazaMediaLibrary.LIVE_STREAM_ID &&
                (player.isPlaying || (player.playWhenReady && player.playbackState == STATE_BUFFERING))
        if (isSingleLiveItem && isSameStreamActive) {
            return Futures.immediateVoidFuture()
        }
        return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
    }

    private fun effectivePlayerError(error: PlaybackException?): PlaybackException? {
        if (error == null || error !== suppressedError) {
            suppressedError = null
        }
        return if (isReconnecting || (error != null && error === suppressedError)) null else error
    }

    private fun stripSeekCommands(commands: Player.Commands): Player.Commands {
        return commands.buildUpon()
            .remove(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .remove(COMMAND_SEEK_BACK)
            .remove(COMMAND_SEEK_FORWARD)
            .remove(COMMAND_SEEK_TO_PREVIOUS)
            .remove(COMMAND_SEEK_TO_NEXT)
            .build()
    }

    private fun wrapTimeline(originalTimeline: Timeline): Timeline {
        if (originalTimeline.isEmpty) return originalTimeline

        val hasTrack = positionTracker.hasTrack
        val durationUs = if (hasTrack) positionTracker.length * 1000L else C.TIME_UNSET

        return object : ForwardingTimeline(originalTimeline) {
            override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long
            ): Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.durationUs = durationUs
                window.presentationStartTimeMs = C.TIME_UNSET
                window.windowStartTimeMs = C.TIME_UNSET
                window.positionInFirstPeriodUs = 0L
                window.isDynamic = !hasTrack
                // Report live until /status provides a track length so Media3 publishes PLAYBACK_POSITION_UNKNOWN
                window.liveConfiguration = if (hasTrack) {
                    null
                } else {
                    window.liveConfiguration ?: MediaItem.LiveConfiguration.UNSET
                }
                window.isSeekable = false
                return window
            }

            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                super.getPeriod(periodIndex, period, setIds)
                period.durationUs = durationUs
                period.positionInWindowUs = 0L
                return period
            }
        }
    }
}
