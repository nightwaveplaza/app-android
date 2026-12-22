package one.plaza.nightwaveplaza

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.plaza.nightwaveplaza.extensions.prepareUri
import one.plaza.nightwaveplaza.helpers.Keys
import one.plaza.nightwaveplaza.helpers.Utils
import one.plaza.nightwaveplaza.player.LiveStreamWrapper
import one.plaza.nightwaveplaza.player.MetadataSyncManager
import one.plaza.nightwaveplaza.player.SleepTimerManager
import timber.log.Timber

/**
 * Provides background audio playback capabilities.
 * Handles HLS streaming, media notifications, and sleep timer functionality.
 */
@UnstableApi
class PlayerService : MediaLibraryService() {
    private lateinit var player: Player
    private lateinit var liveWrapper: LiveStreamWrapper
    private lateinit var syncManager: MetadataSyncManager
    private lateinit var sleepTimerManager: SleepTimerManager
    private lateinit var mediaLibrarySession: MediaLibrarySession

    // Coroutine scope tied to service lifecycle for async operations
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var isSessionReleased = false

    override fun onCreate() {
        super.onCreate()

        // Init player
        initializePlayer()

        // Create wrappers and managers
        liveWrapper = LiveStreamWrapper(player)
        syncManager = MetadataSyncManager(player, liveWrapper)
        sleepTimerManager = SleepTimerManager {
            // what to do on sleep timer
            if (player.isPlaying) player.stop()
        }
        sleepTimerManager.restoreTimerIfNeeded()

        // Init session
        initializeSession()

        // Custom notification with branded icon
        val notificationProvider =  DefaultMediaNotificationProvider
            .Builder(this)
            .setNotificationId(4208)
            .setChannelId("nightwave_plaza_channel")
            .setChannelName(R.string.app_name)
            .build()
        notificationProvider.setSmallIcon(R.drawable.ic_cat_icon)
        setMediaNotificationProvider(notificationProvider)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // a sticky restart after a process kill delivers a null intent, media3 posts no
        // notification for it and the foreground watchdog kills us five seconds later
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)

        if (!player.isPlaying) {
            player.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        syncManager.stopPolling()
        serviceScope.cancel()
        sleepTimerManager.cancelTimer()
        closePlayer()
        Settings.isPlaying = false
    }

    /**
     * Configures ExoPlayer for HLS streaming with resilient error handling
     * and appropriate audio focus management
     */
    private fun initializePlayer() {
        val dataSourceFactory: DataSource.Factory = DefaultHttpDataSource.Factory().setUserAgent(
            Utils.getUserAgent()
        )

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exoPlayer: ExoPlayer = ExoPlayer.Builder(this).apply {
            setAudioAttributes(audioAttributes, true)
            setHandleAudioBecomingNoisy(true)
            setMediaSourceFactory(
                HlsMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            )
        }.build()

        exoPlayer.addListener(playerListener)
        player = exoPlayer
        applyAudioQuality(Settings.lowQualityAudio)
    }

    private fun applyAudioQuality(lowQuality: Boolean) {
        val maxBitrate = if (lowQuality) 70400 else Int.MAX_VALUE
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setMaxAudioBitrate(maxBitrate)
            .build()
    }

    /**
     * Initializes MediaLibrarySession with proper activity navigation intent
     */
    private fun initializeSession() {
        // Single-top intent prevents multiple activity instances
        val intent = Intent(
            applicationContext,
            MainActivity::class.java
        ).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaLibrarySession = MediaLibrarySession.Builder(
            this,
            liveWrapper,
            CustomMediaLibrarySessionCallback()
        ).apply {
            setSessionActivity(pendingIntent)
        }.build()

        isSessionReleased = false
    }

    /**
     * Performs clean shutdown of player resources and service state
     */
    private fun closePlayer() {
        Settings.isPlaying = false

        if (::player.isInitialized) {
            player.removeListener(playerListener)
            player.release()
        }

        if (::mediaLibrarySession.isInitialized && !isSessionReleased) {
            mediaLibrarySession.release()
            isSessionReleased = true
        }
    }

    /**
     * Handles custom commands from clients, especially sleep timer controls
     */
    private inner class CustomMediaLibrarySessionCallback : MediaLibrarySession.Callback {
        override fun onConnectAsync(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.ConnectionResult> {
            val defaultResult = MediaSession.ConnectionResult
                .AcceptedResultBuilder(session, controller)
                .build()
            val sessionCommands = defaultResult.availableSessionCommands.buildUpon().apply {
                if (controller.isTrusted) {
                    add(SessionCommand(Keys.SET_TIMER, Bundle.EMPTY))
                    add(SessionCommand(Keys.SET_AUDIO_QUALITY, Bundle.EMPTY))
                }
            }.build()
            return Futures.immediateFuture(
                MediaSession.ConnectionResult.accept(
                    sessionCommands,
                    defaultResult.availablePlayerCommands
                )
            )
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                Keys.SET_TIMER -> {
                    sleepTimerManager.setTimer(args.getLong("time"))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                Keys.SET_AUDIO_QUALITY -> {
                    val lowQuality = args.getBoolean("lowQuality")
                    Settings.lowQualityAudio = lowQuality
                    applyAudioQuality(lowQuality)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(
                    listOf(prepareUri()),
                    0,
                    C.TIME_UNSET
                )
            )
        }

    }

    /**
     * Monitors player state changes and triggers metadata updates
     */
    private var playerListener: Player.Listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            super.onIsPlayingChanged(isPlaying)
            Settings.isPlaying = isPlaying
            if (isPlaying) {
                syncManager.startPolling(serviceScope)
            } else {
                liveWrapper.positionTracker.freezePosition()
                syncManager.stopPolling()
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncManager.onMetadataChanged(mediaMetadata, serviceScope)
        }

        override fun onPlayerError(error: PlaybackException) {
            // Catch BehindLiveWindowException is music was paused too long
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                // Re-initialize player at the live edge.
                player.seekToDefaultPosition()
                player.prepare()
            } else {
                // Handle other errors
            }
        }
    }

    /**
     * Custom error handling policy with aggressive retries for network issues
     */
    private val loadErrorHandlingPolicy: DefaultLoadErrorHandlingPolicy =
        object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                if (loadErrorInfo.errorCount <= 5 && loadErrorInfo.exception is HttpDataSource.HttpDataSourceException) {
                    return 5000
                }
                return 1000
            }

            override fun getMinimumLoadableRetryCount(dataType: Int): Int = 10
        }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return if (!isSessionReleased) {
            mediaLibrarySession
        } else {
            Timber.w("onGetSession returns null because the session is already released")
            null
        }
    }
}