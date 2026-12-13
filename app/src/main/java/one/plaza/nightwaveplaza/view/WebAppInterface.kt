package one.plaza.nightwaveplaza.view

import android.webkit.JavascriptInterface
import androidx.media3.common.util.UnstableApi
import one.plaza.nightwaveplaza.BuildConfig
import one.plaza.nightwaveplaza.Settings
import one.plaza.nightwaveplaza.helpers.Utils

@UnstableApi
class WebAppInterface(private val callback: WebViewCallback) {
    @JavascriptInterface
    fun playAudio() {
        callback.onPlayAudio()
    }

    @JavascriptInterface
    fun stopAudio() {
        callback.onStopAudio()
    }

    @JavascriptInterface
    fun setBackground(backgroundSrc: String) {
        callback.onSetBackground(backgroundSrc)
    }

    @JavascriptInterface
    fun toggleFullscreen() {
        callback.onToggleFullscreen()
    }

    @JavascriptInterface
    fun getUserAgent(): String {
        return Utils.getUserAgent()
    }

    @JavascriptInterface
    fun setAudioQuality(lowQuality: Boolean) {
        Settings.lowQualityAudio = lowQuality
        callback.onSetAudioQuality(lowQuality)
    }

    @JavascriptInterface
    fun setSleepTimer(sleepTime: Long) {
        callback.onSetSleepTimer(sleepTime)
    }

    @JavascriptInterface
    fun getAuthToken(): String {
        return Settings.userToken
    }

    @JavascriptInterface
    fun setAuthToken(token: String) {
        Settings.userToken = token
    }

    @JavascriptInterface
    fun getAppVersion(): String {
        return "${BuildConfig.VERSION_NAME}-${BuildConfig.VERSION_CODE}"
    }

    // Kept as a no-op stub for compatibility with older web bundles
    @JavascriptInterface
    fun setLanguage(lang: String) {
    }

    @JavascriptInterface
    fun onReady() {
        callback.onReady()
    }

    @JavascriptInterface
    fun setThemeColor(color: String) {
        callback.onSetThemeColor(color)
    }
}