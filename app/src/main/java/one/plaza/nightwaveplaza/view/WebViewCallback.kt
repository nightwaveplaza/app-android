package one.plaza.nightwaveplaza.view

interface WebViewCallback {
    fun onWebViewLoaded()
    fun onWebViewLoadFail()

    fun onPlayAudio()
    fun onStopAudio()
    fun onSetBackground(backgroundSrc: String)
    fun onToggleFullscreen()
    fun onSetSleepTimer(sleepTime: Long)
    fun onSetAudioQuality(lowQuality: Boolean)
    fun onSetThemeColor(color: String)
    fun onReady()
}