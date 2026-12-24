package one.plaza.nightwaveplaza.player

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.plaza.nightwaveplaza.R
import one.plaza.nightwaveplaza.api.ApiClient
import one.plaza.nightwaveplaza.api.Song
import timber.log.Timber

@UnstableApi
class MetadataSyncManager(
    private val player: Player,
    private val wrapper: LiveStreamWrapper,
    private val context: Context
) {
    private val mutex = Mutex()
    private var pollJob: Job? = null

    private var appliedSongId: String? = null
    private var appliedLengthSec: Int = 0
    private var appliedArtist: String? = null
    private var appliedTitle: String? = null

    private companion object {
        const val END_OF_TRACK_SLOP_MS = 1_500L
        const val MIN_POLL_DELAY_MS = 5_000L
        const val MAX_POLL_DELAY_MS = 300_000L
        val backoffDelaysMs = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L, 60_000L)
    }

    /**
     * Entry point for player metadata changes, which is what signals a new song on the stream
     */
    fun onMetadataChanged(metadata: MediaMetadata, scope: CoroutineScope) {
        // Ignore the callback caused by our own replaceMediaItem() call
        if (appliedTitle != null &&
            metadata.artist?.toString() == appliedArtist &&
            metadata.title?.toString() == appliedTitle
        ) {
            return
        }
        if (player.isPlaying) {
            startPolling(scope)
        }
    }

    fun startPolling(scope: CoroutineScope) {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            var errorCount = 0
            while (isActive) {
                val stillPlaying = withContext(Dispatchers.Main) { player.isPlaying }
                if (!stillPlaying) return@launch

                val nextDelayMs = try {
                    mutex.withLock {
                        val status = ApiClient.getStatus()
                        errorCount = 0
                        if (status.song.id.isEmpty()) {
                            MIN_POLL_DELAY_MS
                        } else {
                            withContext(Dispatchers.Main) {
                                // Anchor position to local monotonic clock instead of device wall-clock vs server updatedAt
                                wrapper.positionTracker.update(
                                    positionMs = status.position * 1000L,
                                    lengthMs = status.song.length * 1000L
                                )
                                updateMediaItem(status.song)
                                wrapper.notifyPositionAndDurationChanged()
                            }
                            ((status.song.length - status.position) * 1000L + END_OF_TRACK_SLOP_MS)
                                .coerceIn(MIN_POLL_DELAY_MS, MAX_POLL_DELAY_MS)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "API sync failed")
                    val delayMs = backoffDelaysMs[errorCount.coerceAtMost(backoffDelaysMs.lastIndex)]
                    errorCount++
                    delayMs
                }

                delay(nextDelayMs)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun updateMediaItem(song: Song) {
        val currentItem = player.currentMediaItem ?: return
        if (appliedSongId == song.id &&
            appliedLengthSec == song.length &&
            currentItem.mediaMetadata.artist == song.artist &&
            currentItem.mediaMetadata.title == song.title
        ) {
            return
        }

        val artworkUri = if (song.artworkSrc.isNotBlank()) {
            song.artworkSrc.toUri()
        } else {
            PlazaMediaLibrary.defaultArtworkUri(context)
        }

        val updatedMetadata = MediaMetadata.Builder()
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setTitle(song.title)
            .setStation(context.getString(R.string.app_name))
            .setArtworkUri(artworkUri)
            .setDurationMs(song.length.coerceAtLeast(0) * 1000L)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()

        val updatedItem = currentItem.buildUpon()
            .setMediaMetadata(updatedMetadata)
            .build()

        appliedSongId = song.id
        appliedLengthSec = song.length
        appliedArtist = song.artist
        appliedTitle = song.title
        player.replaceMediaItem(player.currentMediaItemIndex, updatedItem)
    }
}