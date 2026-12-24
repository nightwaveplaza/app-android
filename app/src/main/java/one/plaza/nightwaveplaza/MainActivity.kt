package one.plaza.nightwaveplaza

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InflateException
import android.view.View
import android.view.Window
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.ColorInt
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import androidx.core.view.GravityCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions.withCrossFade
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.launch
import one.plaza.nightwaveplaza.databinding.ActivityMainBinding
import one.plaza.nightwaveplaza.extensions.startPlayback
import one.plaza.nightwaveplaza.extensions.setAudioQuality
import one.plaza.nightwaveplaza.extensions.setSleepTimer
import one.plaza.nightwaveplaza.extensions.toColorIntOrNull
import one.plaza.nightwaveplaza.helpers.Keys
import one.plaza.nightwaveplaza.helpers.StorageHelper
import one.plaza.nightwaveplaza.updater.WebAppUpdateWorker
import one.plaza.nightwaveplaza.view.WebViewCallback
import one.plaza.nightwaveplaza.view.WebViewManager
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Main activity that integrates the web UI, socket connection and media playback.
 * Handles the communication between UI interactions, WebView, Socket and the background player service.
 */
@UnstableApi
class MainActivity : AppCompatActivity(), WebViewCallback {
    private lateinit var binding: ActivityMainBinding

    // Controller for media playback operations
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val controller: MediaController?
        // isDone is true for a cancelled or failed future, get() would throw on it
        get() = controllerFuture?.let {
            if (it.isDone && !it.isCancelled) runCatching { it.get() }.getOrNull() else null
        }

    // WebView manager
    private lateinit var webViewManager: WebViewManager

    // ImageViewer and backgrounds
    private var backgroundImageSrc = "solid"

    private var appIsReady = false
    private var noInternetDialog: AlertDialog? = null

    private enum class UiPlaybackState {
        IDLE,
        BUFFERING,
        PLAYING
    }

    private var lastEmittedPlaybackState: UiPlaybackState? = null
    private var lastEmittedSleepTime: Long? = null
    private var pendingStartPlayback = false

    // Kept as a field because SharedPreferences holds listeners weakly
    private val sleepPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Settings.KEY_SLEEP_TARGET_TIME) {
            runOnUiThread { pushSleepTime() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            enableEdgeToEdge()
        }

        binding = try {
            ActivityMainBinding.inflate(layoutInflater)
        } catch (e: InflateException) {
            // the whole ui is a webview, without a provider there is nothing left to show
            Timber.e(e, "No usable WebView provider")
            Toast.makeText(this, R.string.webview_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        setContentView(binding.root)

        // WebView initialization
        webViewManager = WebViewManager(
            callback = this,
            webView = binding.webview,
            lifecycle = lifecycle
        )
        webViewManager.initialize()
        webViewManager.load()

        val themeColor = Settings.themeColor.toColorIntOrNull()
            ?: Settings.DEFAULT_THEME_COLOR.toColorInt()
        setNavigationBarColor(window, themeColor)
        scheduleBackgroundUpdate()
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.action != Keys.ACTION_PLAY_RADIO) return
        intent.action = null
        val ctrl = controller
        if (ctrl != null) {
            startPlaybackIfIdle(ctrl)
        } else {
            pendingStartPlayback = true
        }
    }

    private fun startPlaybackIfIdle(ctrl: MediaController) {
        val isPlaybackActive = ctrl.isPlaying ||
            (ctrl.playWhenReady && ctrl.playbackState == Player.STATE_BUFFERING)
        if (!isPlaybackActive) {
            ctrl.startPlayback(this)
        }
    }

    /**
     * Schedule view update every 12 hours
     */
    private fun scheduleBackgroundUpdate() {
        val workManager = WorkManager.getInstance(this)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val updateImmediately = false

        if (updateImmediately) {
            val updateRequest = OneTimeWorkRequestBuilder<WebAppUpdateWorker>()
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniqueWork(
                "plaza_dev_update",
                ExistingWorkPolicy.REPLACE,
                updateRequest
            )
        } else {
            val updateRequest = PeriodicWorkRequestBuilder<WebAppUpdateWorker>(
                12, TimeUnit.HOURS,
                15, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .addTag("plaza_update")
                .build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "plaza_update_job",
                ExistingPeriodicWorkPolicy.KEEP,
                updateRequest
            )
        }
    }

    fun setNavigationBarColor(window: Window, @ColorInt color: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.decorView.setBackgroundColor(color)
        } else {
            @Suppress("DEPRECATION")
            window.navigationBarColor = color
        }
    }

    /**
     * Lifecycle methods to handle controller initialization and cleanup
     */
    override fun onStart() {
        super.onStart()
        StorageHelper.prefs.registerOnSharedPreferenceChangeListener(sleepPrefsListener)
        initializeController()
        Timber.d("Lifecycle: onStart")
    }

    override fun onStop() {
        super.onStop()
        StorageHelper.prefs.unregisterOnSharedPreferenceChangeListener(sleepPrefsListener)
        lastEmittedSleepTime = null
        releaseController()
        Timber.d("Lifecycle: onStop")
    }

    override fun onResume() {
        super.onResume()
        setFullscreen()
        Timber.d("Lifecycle: onResume")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        loadBackground()
    }

    override fun onDestroy() {
        super.onDestroy()
        noInternetDialog?.dismiss()
        noInternetDialog = null
    }

    // WebView state preservation
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.webview.saveState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        binding.webview.restoreState(savedInstanceState)
    }

    /**
     * Initialize media controller with the player service
     */
    @UnstableApi
    private fun initializeController() {
        controllerFuture = MediaController.Builder(
            this, SessionToken(this, ComponentName(this, PlayerService::class.java))
        ).buildAsync().apply {
            addListener({ setupController() }, MoreExecutors.directExecutor())
        }
    }

    /**
     * Configure controller with listener
     */
    private fun setupController() {
        controller?.let {
            it.addListener(playerListener)
            pushPlaybackState(force = true)
            if (pendingStartPlayback) {
                pendingStartPlayback = false
                startPlaybackIfIdle(it)
            }
        }
    }

    /**
     * Clean up media controller resources
     */
    private fun releaseController() {
        val future = controllerFuture ?: return
        // releaseFuture() cancels a pending future synchronously, which runs the build
        // listener on directExecutor, so drop the reference before it can be read back
        controllerFuture = null
        lastEmittedPlaybackState = null

        if (future.isDone && !future.isCancelled) {
            runCatching { future.get().removeListener(playerListener) }
        }
        MediaController.releaseFuture(future)
    }
    /**
     * Media player state listener to sync UI with playback state
     */
    private var playerListener: Player.Listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAYER_ERROR
                )
            ) {
                pushPlaybackState()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Timber.e(error)
        }
    }

    /**
     * Apply fullscreen mode based on current settings
     */
    private fun setFullscreen() {
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)

        if (Settings.fullScreen) {
            // immersive mode, hide all
            insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }

        // call insets recalc css
        window.decorView.requestApplyInsets()
    }

    /**
     * Show window in WebView based on navigation item selected
     */
    private fun showWindow(view: View) {
        val windowTag = view.tag.toString()
        webViewManager.emitEvent("window:open", windowTag)
        binding.drawer.closeDrawers()
    }

    /**
     * Update WebView with current playback state
     */
    private fun pushPlaybackState(force: Boolean = false) {
        controller?.let { ctrl ->
            val state = when {
                ctrl.isPlaying -> UiPlaybackState.PLAYING
                ctrl.playWhenReady && ctrl.playbackState == Player.STATE_BUFFERING -> UiPlaybackState.BUFFERING
                else -> UiPlaybackState.IDLE
            }
            if (force || state != lastEmittedPlaybackState) {
                lastEmittedPlaybackState = state
                when (state) {
                    UiPlaybackState.PLAYING -> webViewManager.emitEvent("player:playing", true)
                    UiPlaybackState.BUFFERING -> webViewManager.emitEvent("player:buffering", true)
                    UiPlaybackState.IDLE -> webViewManager.emitEvent("player:playing", false)
                }
            }
        }
        pushSleepTime(force)
    }

    private fun pushSleepTime(force: Boolean = false) {
        val targetTime = Settings.sleepTargetTime
        if (force || targetTime != lastEmittedSleepTime) {
            lastEmittedSleepTime = targetTime
            webViewManager.emitEvent("player:sleeptime", targetTime)
        }
    }

    /**
     * Show no internet connection dialog
     */
    private fun notifyNoInternet() {
        if (isFinishing || isDestroyed || noInternetDialog?.isShowing == true) return

        noInternetDialog = AlertDialog.Builder(this)
            .setTitle("No Connection")
            .setMessage(getString(R.string.no_internet))
            .setCancelable(false)
            .setPositiveButton("Exit") { _, _ -> finish() }
            .setNegativeButton("Retry") { dialog, _ ->
                dialog.cancel()
                webViewManager.load()
            }
            .create()
            .apply {
                setOnDismissListener { noInternetDialog = null }
                show()
            }
    }

    /**
     * Load background image or clear it if set to solid
     */
    private fun loadBackground() {
        lifecycleScope.launch {
            if (backgroundImageSrc != "solid") {
                Glide.with(this@MainActivity)
                    .load(backgroundImageSrc)
                    .override(binding.bgView.width, binding.bgView.height)
                    .fitCenter()
                    .transition(withCrossFade())
                    .into(binding.bgView)
            } else {
                Glide.with(this@MainActivity).clear(binding.bgView)
            }
        }
    }

    /**
     * WebView callback implementations
     */
    override fun onWebViewLoadFail() {
        lifecycleScope.launch { notifyNoInternet() }
    }

    override fun onWebViewLoaded() {
    }

    override fun onPlayAudio() {
        lifecycleScope.launch {
            controller?.let {
                if (it.isPlaying || (it.playWhenReady && it.playbackState == Player.STATE_BUFFERING)) {
                    it.pause()
                } else {
                    it.startPlayback(this@MainActivity)
                }
            }
        }
    }

    override fun onStopAudio() {
        lifecycleScope.launch { controller?.pause() }
    }

    override fun onSetBackground(backgroundSrc: String) {
        backgroundImageSrc = backgroundSrc
        loadBackground()
    }

    override fun onToggleFullscreen() {
        lifecycleScope.launch {
            Settings.fullScreen = !Settings.fullScreen
            setFullscreen()
        }
    }

    override fun onSetSleepTimer(sleepTime: Long) {
        lifecycleScope.launch { controller?.setSleepTimer(sleepTime) }
    }

    override fun onSetAudioQuality(lowQuality: Boolean) {
        lifecycleScope.launch { controller?.setAudioQuality(lowQuality) }
    }

    override fun onSetThemeColor(color: String) {
        // don't persist an unparseable color, it would crash on every next start
        val colorInt = color.toColorIntOrNull() ?: return

        lifecycleScope.launch {
            Settings.themeColor = color
            setNavigationBarColor(window, colorInt)
        }
    }

    override fun onReady() {
        appIsReady = true
        lifecycleScope.launch {
            pushPlaybackState(force = true)
        }
    }
}