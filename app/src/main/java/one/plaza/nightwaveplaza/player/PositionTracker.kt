package one.plaza.nightwaveplaza.player

import android.os.SystemClock
import androidx.media3.common.Player

class PositionTracker(private val player: Player) {
    var position = 0L
        private set
    var length = 0L
        private set
    var localUpdatedAt = 0L
        private set
    var latestPosition = 0L
        private set

    val hasTrack: Boolean
        get() = localUpdatedAt > 0L && length > 0L

    fun update(positionMs: Long, lengthMs: Long) {
        val safeLength = lengthMs.coerceAtLeast(0L)
        val safePosition = positionMs.coerceIn(0L, safeLength)
        length = safeLength
        position = safePosition
        // Reset cached position so BUFFERING/paused callers don't see the previous track's value
        latestPosition = safePosition
        localUpdatedAt = SystemClock.elapsedRealtime()
    }

    fun freezePosition() {
        if (!hasTrack) return
        val elapsed = SystemClock.elapsedRealtime() - localUpdatedAt
        latestPosition = (position + elapsed).coerceIn(0L, length)
    }

    fun getCurrentPosition(): Long {
        // Never return C.TIME_UNSET here; LiveStreamWrapper marks the item live until synced
        if (!hasTrack) return 0L
        if (!player.isPlaying) return latestPosition.coerceIn(0L, length)

        val elapsedSinceUpdate = SystemClock.elapsedRealtime() - localUpdatedAt
        latestPosition = (position + elapsedSinceUpdate).coerceIn(0L, length)
        return latestPosition
    }
}