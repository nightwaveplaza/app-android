package one.plaza.nightwaveplaza.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import one.plaza.nightwaveplaza.R

object PlazaMediaLibrary {
    const val ROOT_ID = "nightwave_root"
    const val RECENT_ROOT_ID = "nightwave_recent"
    const val RADIO_CATEGORY_ID = "nightwave_radio"
    const val LIVE_STREAM_ID = "nightwave_live_stream"
    const val STREAM_URI = "https://radio.plaza.one/hls.m3u8"

    // Numeric R.raw URI prevents shrinkResources from removing the artwork and works with RawResourceDataSource
    fun defaultArtworkUri(context: Context): Uri =
        Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath(R.raw.auto_station_artwork.toString())
            .build()

    fun createRootItem(context: Context, isRecent: Boolean = false): MediaItem =
        MediaItem.Builder()
            .setMediaId(if (isRecent) RECENT_ROOT_ID else ROOT_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(context.getString(R.string.app_name))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                    .build()
            )
            .build()

    fun createRadioCategoryItem(context: Context): MediaItem =
        MediaItem.Builder()
            .setMediaId(RADIO_CATEGORY_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(context.getString(R.string.auto_radio_tab))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                    .build()
            )
            .build()

    fun createLiveStreamItem(context: Context): MediaItem =
        MediaItem.Builder()
            .setMediaId(LIVE_STREAM_ID)
            .setUri(STREAM_URI)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(context.getString(R.string.app_name))
                    .setSubtitle(context.getString(R.string.auto_station_subtitle))
                    .setArtworkUri(defaultArtworkUri(context))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .build()
            )
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder().setMaxOffsetMs(5000).build()
            )
            .build()
}
