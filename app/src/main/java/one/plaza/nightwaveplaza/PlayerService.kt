package one.plaza.nightwaveplaza

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.plaza.nightwaveplaza.api.ApiClient
import one.plaza.nightwaveplaza.helpers.Keys
import one.plaza.nightwaveplaza.player.ArtworkBitmapLoader
import one.plaza.nightwaveplaza.player.LiveStreamWrapper
import one.plaza.nightwaveplaza.player.MetadataSyncManager
import one.plaza.nightwaveplaza.player.PlazaMediaLibrary
import one.plaza.nightwaveplaza.player.SleepTimerManager
import timber.log.Timber

/**
 * Provides background audio playback capabilities.
 * Handles HLS streaming, media notifications, and sleep timer functionality.
 */
@UnstableApi
class PlayerService : MediaLibraryService() {
    private companion object {
        val reconnectBackoffMs = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L)
        const val MAX_RECOVERY_RETRIES = 3
    }

    private lateinit var player: Player
    private lateinit var liveWrapper: LiveStreamWrapper
    private lateinit var syncManager: MetadataSyncManager
    private lateinit var sleepTimerManager: SleepTimerManager
    private lateinit var mediaLibrarySession: MediaLibrarySession

    // Coroutine scope tied to service lifecycle for async operations
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var isSessionReleased = false

    private var reconnectCallback: ConnectivityManager.NetworkCallback? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var recoveryAttempt = 0

    override fun onCreate() {
        super.onCreate()

        // Init player
        initializePlayer()

        // Create wrappers and managers
        liveWrapper = LiveStreamWrapper(player, applicationContext)
        syncManager = MetadataSyncManager(player, liveWrapper, applicationContext)
        sleepTimerManager = SleepTimerManager(applicationContext, serviceScope) {
            // Pause before stop so playWhenReady is false and reconnect cannot restart playback
            if (player.playWhenReady || player.isPlaying) {
                player.pause()
                player.stop()
            } else {
                cancelReconnect()
            }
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

        if (!player.playWhenReady) {
            cancelReconnect()
            player.pause()
            player.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        syncManager.stopPolling()
        cancelReconnect()
        serviceScope.cancel()
        sleepTimerManager.release()
        closePlayer()
    }

    /**
     * Configures ExoPlayer for HLS streaming with resilient error handling
     * and appropriate audio focus management
     */
    private fun initializePlayer() {
        val dataSourceFactory: DataSource.Factory = OkHttpDataSource.Factory(ApiClient.client)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exoPlayer: ExoPlayer = ExoPlayer.Builder(this).apply {
            setAudioAttributes(audioAttributes, true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_NETWORK)
            setMediaSourceFactory(HlsMediaSource.Factory(dataSourceFactory))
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
            setBitmapLoader(CacheBitmapLoader(ArtworkBitmapLoader(this@PlayerService)))
        }.build()

        isSessionReleased = false
    }

    /**
     * Performs clean shutdown of player resources and service state
     */
    private fun closePlayer() {
        if (::mediaLibrarySession.isInitialized && !isSessionReleased) {
            mediaLibrarySession.release()
            isSessionReleased = true
        }

        if (::player.isInitialized) {
            player.removeListener(playerListener)
            if (::liveWrapper.isInitialized) {
                liveWrapper.release()
            } else {
                player.release()
            }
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
            // Restrict external Auto controllers to minimal radio commands and prevent queue mutations
            val isAutoController =
                session.isAutoCompanionController(controller) ||
                    session.isAutomotiveController(controller)
            val baseResult = MediaSession.ConnectionResult
                .AcceptedResultBuilder(session, controller)
                .build()
            val playerCommands = when {
                isAutoController && !controller.isTrusted ->
                    MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS
                        .buildUpon()
                        .add(Player.COMMAND_PLAY_PAUSE)
                        .add(Player.COMMAND_PREPARE)
                        .add(Player.COMMAND_STOP)
                        .add(Player.COMMAND_SET_MEDIA_ITEM)
                        .build()
                isAutoController ->
                    baseResult.availablePlayerCommands
                        .buildUpon()
                        .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                        .build()
                else -> baseResult.availablePlayerCommands
            }
            val sessionCommands = baseResult.availableSessionCommands.buildUpon().apply {
                if (controller.isTrusted) {
                    add(SessionCommand(Keys.SET_TIMER, Bundle.EMPTY))
                    add(SessionCommand(Keys.SET_AUDIO_QUALITY, Bundle.EMPTY))
                }
            }.build()
            return Futures.immediateFuture(
                MediaSession.ConnectionResult.accept(
                    sessionCommands,
                    playerCommands
                )
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val isRecent = params?.isRecent == true
            val extras = Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            }
            val responseParams = LibraryParams.Builder()
                .setRecent(isRecent)
                .setOffline(false)
                .setSuggested(params?.isSuggested == true)
                .setExtras(extras)
                .build()
            return Futures.immediateFuture(
                LibraryResult.ofItem(
                    PlazaMediaLibrary.createRootItem(applicationContext, isRecent = isRecent),
                    responseParams
                )
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val children = when (parentId) {
                PlazaMediaLibrary.ROOT_ID ->
                    ImmutableList.of(PlazaMediaLibrary.createRadioCategoryItem(applicationContext))
                PlazaMediaLibrary.RADIO_CATEGORY_ID,
                PlazaMediaLibrary.RECENT_ROOT_ID ->
                    ImmutableList.of(PlazaMediaLibrary.createLiveStreamItem(applicationContext))
                else ->
                    return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
            }
            val items = if (page == 0) children else ImmutableList.of()
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when (mediaId) {
                PlazaMediaLibrary.ROOT_ID ->
                    PlazaMediaLibrary.createRootItem(applicationContext, isRecent = false)
                PlazaMediaLibrary.RECENT_ROOT_ID ->
                    PlazaMediaLibrary.createRootItem(applicationContext, isRecent = true)
                PlazaMediaLibrary.RADIO_CATEGORY_ID ->
                    PlazaMediaLibrary.createRadioCategoryItem(applicationContext)
                PlazaMediaLibrary.LIVE_STREAM_ID ->
                    PlazaMediaLibrary.createLiveStreamItem(applicationContext)
                else ->
                    return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
            }
            return Futures.immediateFuture(LibraryResult.ofItem(item, null))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val isLiveActive =
                player.currentMediaItem?.mediaId == PlazaMediaLibrary.LIVE_STREAM_ID &&
                    (player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING))
            val resolved = mediaItems.map { item ->
                when {
                    item.localConfiguration != null -> item
                    item.mediaId == PlazaMediaLibrary.LIVE_STREAM_ID ||
                        item.requestMetadata.searchQuery != null -> {
                        if (isLiveActive) {
                            player.currentMediaItem ?: PlazaMediaLibrary.createLiveStreamItem(applicationContext)
                        } else {
                            PlazaMediaLibrary.createLiveStreamItem(applicationContext)
                        }
                    }
                    else -> item
                }
            }.toMutableList()
            if (resolved.any { it.localConfiguration == null }) {
                return Futures.immediateFailedFuture(UnsupportedOperationException())
            }
            return Futures.immediateFuture(resolved)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            session.notifySearchResultChanged(browser, query, 1, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = if (page == 0) {
                ImmutableList.of(PlazaMediaLibrary.createLiveStreamItem(applicationContext))
            } else {
                ImmutableList.of()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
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
                    listOf(PlazaMediaLibrary.createLiveStreamItem(applicationContext)),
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
        private var interruptedByAudioFocus = false

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            // ExoPlayer resumes after transient focus loss without going through the session's play command
            val wasInterrupted = interruptedByAudioFocus
            interruptedByAudioFocus =
                playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            if (wasInterrupted &&
                playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                player.playWhenReady &&
                player.isCurrentMediaItemLive
            ) {
                player.seekToDefaultPosition()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            super.onIsPlayingChanged(isPlaying)
            if (isPlaying) {
                cancelReconnect()
                syncManager.startPolling(serviceScope)
            } else {
                liveWrapper.positionTracker.freezePosition()
                syncManager.stopPolling()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                cancelReconnect(suppressCurrentError = true)
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncManager.onMetadataChanged(mediaMetadata, serviceScope)
        }

        override fun onPlayerError(error: PlaybackException) {
            // Catch BehindLiveWindowException if music was paused too long
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                cancelReconnect()
                restartPlaybackAtLiveEdge()
                return
            }
            if (!player.playWhenReady) return

            when {
                isNetworkError(error) -> {
                    Timber.w(error, "Network playback error, scheduling reconnect")
                    // ExoPlayer gives up once its load retries are exhausted, so recovery is driven here
                    reconnectWhenNetworkAvailable()
                }
                isRecoverablePlaybackError(error) && recoveryAttempt < MAX_RECOVERY_RETRIES -> {
                    recoveryAttempt++
                    Timber.w(error, "Recoverable playback error (attempt $recoveryAttempt/$MAX_RECOVERY_RETRIES), retrying")
                    scheduleReconnect()
                }
                else -> {
                    Timber.e(error, "Unrecoverable playback error, stopping playback")
                    cancelReconnect()
                    player.pause()
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // A server glitch can serve a finished playlist; the player then ends without raising an error
            if (playbackState == Player.STATE_ENDED && player.playWhenReady) {
                scheduleReconnect()
            }
        }
    }

    private fun isNetworkError(error: PlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_REMOTE_ERROR -> true
        else -> false
    }

    private fun isRecoverablePlaybackError(error: PlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> true
        else -> false
    }

    private fun restartPlaybackAtLiveEdge() {
        player.seekToDefaultPosition()
        player.prepare()
    }

    private fun reloadLiveStream() {
        player.setMediaItem(PlazaMediaLibrary.createLiveStreamItem(applicationContext))
        player.prepare()
    }

    private fun shouldAttemptReconnect(): Boolean {
        val needsRecovery = player.playerError != null || player.playbackState == Player.STATE_ENDED
        return player.playWhenReady && needsRecovery && player.currentMediaItem != null
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        if (::liveWrapper.isInitialized) {
            liveWrapper.setReconnecting(true)
        }
        val delayMs = reconnectBackoffMs[reconnectAttempt.coerceAtMost(reconnectBackoffMs.lastIndex)]
        reconnectAttempt++
        reconnectJob = serviceScope.launch {
            delay(delayMs)
            reconnectJob = null
            if (shouldAttemptReconnect()) {
                if (player.playbackState == Player.STATE_ENDED) {
                    reloadLiveStream()
                } else {
                    restartPlaybackAtLiveEdge()
                }
            } else if (::liveWrapper.isInitialized &&
                !player.isPlaying &&
                player.playbackState != Player.STATE_BUFFERING
            ) {
                liveWrapper.setReconnecting(false)
            }
        }
    }

    private fun hasActiveInternetNetwork(connectivityManager: ConnectivityManager): Boolean {
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun reconnectWhenNetworkAvailable() {
        if (reconnectCallback != null || reconnectJob?.isActive == true) return
        if (::liveWrapper.isInitialized) {
            liveWrapper.setReconnecting(true)
        }

        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        if (connectivityManager == null || hasActiveInternetNetwork(connectivityManager)) {
            scheduleReconnect()
            return
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val current = this
                // Arrives on a binder thread; player state must be touched on main
                serviceScope.launch {
                    if (reconnectCallback !== current) return@launch
                    unregisterReconnectCallback()
                    reconnectAttempt = 0
                    scheduleReconnect()
                }
            }
        }

        reconnectCallback = callback
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(callback)
        }.onFailure { error ->
            Timber.w(error, "Failed to register default network callback, falling back to timer")
            reconnectCallback = null
            scheduleReconnect()
        }
    }

    private fun unregisterReconnectCallback() {
        reconnectCallback?.let { callback ->
            runCatching {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
            }
            reconnectCallback = null
        }
    }

    private fun cancelReconnect(suppressCurrentError: Boolean = false) {
        reconnectJob?.cancel()
        reconnectJob = null
        unregisterReconnectCallback()
        reconnectAttempt = 0
        recoveryAttempt = 0
        if (::liveWrapper.isInitialized) {
            liveWrapper.setReconnecting(false, suppressCurrentError = suppressCurrentError)
        }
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