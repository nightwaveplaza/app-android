package one.plaza.nightwaveplaza.extensions

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import one.plaza.nightwaveplaza.helpers.Keys


fun MediaController.startPlayback() {
    if (currentMediaItem == null || playbackState == Player.STATE_ENDED) {
        setMediaItem(prepareUri())
    }
    if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
        prepare()
    }
    play()
}

fun prepareUri(): MediaItem {
    return MediaItem.Builder()
        .setMediaId("nightwave_live_stream")
        .setUri("https://radio.plaza.one/hls.m3u8")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Nightwave Plaza")
                .build()
        )
        .setLiveConfiguration(
            MediaItem.LiveConfiguration.Builder().setMaxOffsetMs(5000).build()
        )
        .build()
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