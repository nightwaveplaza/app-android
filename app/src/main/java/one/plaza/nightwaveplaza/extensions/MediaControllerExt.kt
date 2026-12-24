package one.plaza.nightwaveplaza.extensions

import android.content.Context
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import one.plaza.nightwaveplaza.helpers.Keys
import one.plaza.nightwaveplaza.player.PlazaMediaLibrary


fun MediaController.startPlayback(context: Context) {
    if (currentMediaItem == null || playbackState == Player.STATE_ENDED) {
        setMediaItem(PlazaMediaLibrary.createLiveStreamItem(context))
    }
    if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
        prepare()
    }
    play()
}

fun MediaController.setSleepTimer(time: Long) {
    val b = Bundle()
    b.putLong("time", time)
    sendCustomCommand(SessionCommand(Keys.SET_TIMER, Bundle.EMPTY), b)
}

fun MediaController.setAudioQuality(lowQuality: Boolean) {
    val b = Bundle()
    b.putBoolean("lowQuality", lowQuality)
    sendCustomCommand(SessionCommand(Keys.SET_AUDIO_QUALITY, Bundle.EMPTY), b)
}