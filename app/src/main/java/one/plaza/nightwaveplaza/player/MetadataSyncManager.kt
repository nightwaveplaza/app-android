package one.plaza.nightwaveplaza.player

import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.plaza.nightwaveplaza.api.ApiClient
import timber.log.Timber

@UnstableApi
class MetadataSyncManager(
    private val player: Player,
    private val wrapper: LiveStreamWrapper,
    private val sessionBuilder: () -> MediaLibraryService.MediaLibrarySession? // Lazy getting session
) {
    private val mutex = Mutex()
    private var syncJob: Job? = null

    private var appliedArtist: String? = null
    private var appliedTitle: String? = null

    private companion object {
        val retryDelaysMs = longArrayOf(2_000L, 5_000L, 10_000L)
    }

    /**
     * Entry point for player metadata changes, which is what signals a new song on the stream
     */
    fun onMetadataChanged(metadata: MediaMetadata, scope: CoroutineScope) {
        // updateMediaItem() replaces the item and gets this called back with its own values
        if (appliedTitle != null &&
            metadata.artist?.toString() == appliedArtist &&
            metadata.title?.toString() == appliedTitle
        ) {
            return
        }
        fetchAndUpdate(scope)
    }

    fun fetchAndUpdate(scope: CoroutineScope) {
        syncJob?.cancel()
        syncJob = scope.launch(Dispatchers.IO) {
            for (attempt in 0..retryDelaysMs.size) {
                if (attempt > 0) {
                    delay(retryDelaysMs[attempt - 1])
                    val stillPlaying = withContext(Dispatchers.Main) { player.isPlaying }
                    if (!stillPlaying) return@launch
                }

                val succeeded = mutex.withLock {
                    try {
                        val status = ApiClient.getStatus()
                        if (status.song.id.isEmpty()) return@withLock true

                        withContext(Dispatchers.Main) {
                            val serverTimeMs = status.updatedAt * 1000L
                            val networkDelayMs = System.currentTimeMillis() - serverTimeMs
                            val safeDelay = if (networkDelayMs > 0) networkDelayMs else 0L

                            wrapper.positionTracker.apply {
                                position = (status.position * 1000L) + safeDelay
                                length = status.song.length * 1000L
                                localUpdatedAt = SystemClock.elapsedRealtime()
                            }

                            updateMediaItem(status.song)
                            forceSessionUpdate()
                        }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "API sync failed (attempt ${attempt + 1})")
                        false
                    }
                }
                if (succeeded) return@launch
            }
        }
    }

    private fun updateMediaItem(song: one.plaza.nightwaveplaza.api.Song) {
        val currentItem = player.currentMediaItem ?: return
        if (song.artist == currentItem.mediaMetadata.artist && song.title == currentItem.mediaMetadata.title) return

        val updatedMetadata = MediaMetadata.Builder()
            .setArtist(song.artist)
            .setTitle(song.title)
            .setArtworkUri(song.artworkSrc.toUri())
            .setDurationMs(song.length * 1000L)
            .build()

        val updatedItem = currentItem.buildUpon()
            .setMediaMetadata(updatedMetadata)
            .build()

        appliedArtist = song.artist
        appliedTitle = song.title
        player.replaceMediaItem(player.currentMediaItemIndex, updatedItem)
    }

    private fun forceSessionUpdate() {
        val session = sessionBuilder() ?: return
        session.connectedControllers.forEach { session.setCustomLayout(it, emptyList()) }
    }
}