package one.plaza.nightwaveplaza.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline
import one.plaza.nightwaveplaza.extensions.prepareUri
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

@UnstableApi
class LiveStreamWrapper(player: Player) : ForwardingPlayer(player) {
    val positionTracker = PositionTracker(player)
    private val listeners = CopyOnWriteArraySet<Player.Listener>()
    private val listenerProxies = ConcurrentHashMap<Player.Listener, Player.Listener>()
    private var isReconnecting = false
    private var suppressedError: PlaybackException? = null

    override fun addListener(listener: Player.Listener) {
        listeners.add(listener)
        val proxy = listenerProxies.getOrPut(listener) { ReconnectingListener(listener) }
        super.addListener(proxy)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        val proxy = listenerProxies.remove(listener) ?: listener
        super.removeListener(proxy)
    }

    // Mask idle/ended/error as buffering during reconnect so the notification keeps
    // its spinner and MediaSessionService stays in the foreground
    fun setReconnecting(reconnecting: Boolean, suppressCurrentError: Boolean = false) {
        val nextSuppressedError = when {
            reconnecting -> null
            suppressCurrentError && isReconnecting -> super.getPlayerError()
            else -> null
        }
        if (isReconnecting == reconnecting && suppressedError === nextSuppressedError) return
        isReconnecting = reconnecting
        suppressedError = nextSuppressedError
        notifyReconnectingStateChanged()
    }

    private fun effectivePlayerError(error: PlaybackException?): PlaybackException? {
        if (error == null || error !== suppressedError) {
            suppressedError = null
        }
        return if (isReconnecting || (error != null && error === suppressedError)) null else error
    }

    override fun getPlaybackState(): Int = maskPlaybackState(super.getPlaybackState())

    override fun getPlayerError(): PlaybackException? = effectivePlayerError(super.getPlayerError())

    override fun isLoading(): Boolean = if (isReconnecting) true else super.isLoading()

    private fun maskPlaybackState(playbackState: Int): Int {
        return if (isReconnecting &&
            (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED)
        ) {
            Player.STATE_BUFFERING
        } else {
            playbackState
        }
    }

    private fun notifyReconnectingStateChanged() {
        val state = playbackState
        val error = playerError
        val loading = isLoading
        val events = Player.Events(
            FlagSet.Builder()
                .add(Player.EVENT_PLAYBACK_STATE_CHANGED)
                .add(Player.EVENT_PLAYER_ERROR)
                .add(Player.EVENT_IS_LOADING_CHANGED)
                .build()
        )
        listeners.forEach { listener ->
            listener.onPlaybackStateChanged(state)
            listener.onPlayerErrorChanged(error)
            listener.onIsLoadingChanged(loading)
            listener.onEvents(this, events)
        }
    }

    override fun play() {
        val rawState = super.getPlaybackState()
        if (currentMediaItem == null || rawState == Player.STATE_ENDED) {
            super.setMediaItem(prepareUri())
            super.prepare()
        } else if (rawState == Player.STATE_IDLE) {
            super.prepare()
        } else if (rawState == Player.STATE_READY && !playWhenReady) {
            // Jump to live edge when resuming after pause to avoid stale buffered audio or BehindLiveWindowException
            super.seekToDefaultPosition()
        }
        super.play()
    }

    private fun isStrippedSeekCommand(command: Int): Boolean =
        command == COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM ||
            command == COMMAND_SEEK_BACK ||
            command == COMMAND_SEEK_FORWARD ||
            command == COMMAND_SEEK_TO_PREVIOUS ||
            command == COMMAND_SEEK_TO_NEXT

    private fun stripSeekCommands(commands: Player.Commands): Player.Commands {
        return commands.buildUpon()
            .remove(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .remove(COMMAND_SEEK_BACK)
            .remove(COMMAND_SEEK_FORWARD)
            .remove(COMMAND_SEEK_TO_PREVIOUS)
            .remove(COMMAND_SEEK_TO_NEXT)
            .build()
    }

    override fun getAvailableCommands(): Player.Commands =
        stripSeekCommands(super.getAvailableCommands())

    override fun isCommandAvailable(command: Int): Boolean =
        if (isStrippedSeekCommand(command)) false else super.isCommandAvailable(command)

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

    private inner class ReconnectingListener(
        private val delegate: Player.Listener
    ) : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            delegate.onEvents(player, events)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            delegate.onTimelineChanged(currentTimeline, reason)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            delegate.onMediaItemTransition(mediaItem, reason)
        }

        override fun onTracksChanged(tracks: Tracks) {
            delegate.onTracksChanged(tracks)
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            delegate.onMediaMetadataChanged(mediaMetadata)
        }

        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) {
            delegate.onPlaylistMetadataChanged(mediaMetadata)
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            delegate.onIsLoadingChanged(if (isReconnecting) true else isLoading)
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onLoadingChanged(isLoading: Boolean) {
            delegate.onLoadingChanged(if (isReconnecting) true else isLoading)
        }

        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            delegate.onAvailableCommandsChanged(stripSeekCommands(availableCommands))
        }

        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
            delegate.onTrackSelectionParametersChanged(parameters)
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
            delegate.onPlayerStateChanged(playWhenReady, maskPlaybackState(playbackState))
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            delegate.onPlaybackStateChanged(maskPlaybackState(playbackState))
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            delegate.onPlayWhenReadyChanged(playWhenReady, reason)
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            delegate.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            delegate.onIsPlayingChanged(isPlaying)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            delegate.onRepeatModeChanged(repeatMode)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            delegate.onShuffleModeEnabledChanged(shuffleModeEnabled)
        }

        override fun onPlayerError(error: PlaybackException) {
            effectivePlayerError(error)?.let { delegate.onPlayerError(it) }
        }

        override fun onPlayerErrorChanged(error: PlaybackException?) {
            delegate.onPlayerErrorChanged(effectivePlayerError(error))
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onPositionDiscontinuity(reason: Int) {
            delegate.onPositionDiscontinuity(reason)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            delegate.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            delegate.onPlaybackParametersChanged(playbackParameters)
        }

        override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) {
            delegate.onSeekBackIncrementChanged(seekBackIncrementMs)
        }

        override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) {
            delegate.onSeekForwardIncrementChanged(seekForwardIncrementMs)
        }

        override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) {
            delegate.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            delegate.onVideoSizeChanged(videoSize)
        }

        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            delegate.onSurfaceSizeChanged(width, height)
        }

        override fun onRenderedFirstFrame() {
            delegate.onRenderedFirstFrame()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            delegate.onAudioSessionIdChanged(audioSessionId)
        }

        override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) {
            delegate.onAudioAttributesChanged(audioAttributes)
        }

        override fun onVolumeChanged(volume: Float) {
            delegate.onVolumeChanged(volume)
        }

        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) {
            delegate.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCues(cues: List<Cue>) {
            delegate.onCues(cues)
        }

        override fun onCues(cueGroup: CueGroup) {
            delegate.onCues(cueGroup)
        }

        override fun onMetadata(metadata: Metadata) {
            delegate.onMetadata(metadata)
        }

        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
            delegate.onDeviceInfoChanged(deviceInfo)
        }

        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
            delegate.onDeviceVolumeChanged(volume, muted)
        }
    }
}