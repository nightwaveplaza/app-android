package one.plaza.nightwaveplaza.player

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.plaza.nightwaveplaza.Settings
import one.plaza.nightwaveplaza.helpers.Keys
import timber.log.Timber

class SleepTimerManager(
    context: Context,
    private val scope: CoroutineScope,
    private val onStopPlayback: () -> Unit
) {
    private companion object {
        const val SLEEP_TIMER_REQUEST_CODE = 4209
        const val EXPIRY_TOLERANCE_MS = 500L
    }

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private var timerJob: Job? = null
    private var scheduledTargetTime: Long = 0L
    private var scheduledDeadlineElapsed: Long = 0L
    private var isReceiverRegistered = false

    private val alarmPendingIntent: PendingIntent by lazy {
        val intent = Intent(Keys.ACTION_SLEEP_TIMER_EXPIRED).setPackage(appContext.packageName)
        PendingIntent.getBroadcast(
            appContext,
            SLEEP_TIMER_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val alarmReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Keys.ACTION_SLEEP_TIMER_EXPIRED) {
                onTimerExpired()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            appContext,
            alarmReceiver,
            IntentFilter(Keys.ACTION_SLEEP_TIMER_EXPIRED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isReceiverRegistered = true
    }

    fun setTimer(targetTime: Long) {
        if (targetTime <= 0L) {
            cancelTimer()
            return
        }

        // Ignore echo calls from WebView after native pushes player:sleeptime
        if (targetTime == Settings.sleepTargetTime &&
            scheduledTargetTime == targetTime &&
            timerJob?.isActive == true
        ) {
            return
        }

        val durationMs = targetTime - System.currentTimeMillis()
        if (durationMs <= 0L) {
            Timber.w("Ignored sleep timer: targetTime is in the past")
            cancelTimer()
            return
        }

        Timber.d("Sleep timer set to fire at $targetTime (in $durationMs ms)")
        Settings.sleepTargetTime = targetTime
        schedule(targetTime, durationMs)
    }

    fun restoreTimerIfNeeded() {
        val targetTime = Settings.sleepTargetTime
        if (targetTime == 0L) return

        val durationMs = targetTime - System.currentTimeMillis()
        if (durationMs > 0L) {
            Timber.d("Sleep timer restored: $durationMs ms left")
            schedule(targetTime, durationMs)
        } else {
            Timber.d("Sleep timer expired while app was dead")
            cancelTimer()
            onStopPlayback()
        }
    }

    fun cancelTimer() {
        val hadState = timerJob != null || scheduledTargetTime != 0L || Settings.sleepTargetTime != 0L
        clearScheduled()
        if (Settings.sleepTargetTime != 0L) {
            Settings.sleepTargetTime = 0L
        }
        if (hadState) {
            Timber.d("Sleep timer cancelled")
        }
    }

    // Tear down active handles without clearing sleepTargetTime so timers survive service restarts
    fun release() {
        clearScheduled()
        if (isReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(alarmReceiver) }
            isReceiverRegistered = false
        }
    }

    private fun schedule(targetTime: Long, durationMs: Long) {
        clearScheduled()
        scheduledTargetTime = targetTime
        val deadlineElapsed = SystemClock.elapsedRealtime() + durationMs
        scheduledDeadlineElapsed = deadlineElapsed

        timerJob = scope.launch {
            delay(durationMs)
            onTimerExpired()
        }

        runCatching {
            alarmManager?.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                deadlineElapsed,
                alarmPendingIntent
            )
        }.onFailure { error ->
            Timber.w(error, "Failed to schedule Doze backup alarm for sleep timer")
        }
    }

    private fun onTimerExpired() {
        val targetTime = Settings.sleepTargetTime
        if (targetTime == 0L) return

        // Compare against monotonic clock so setting system time backwards cannot extend an active timer
        val remainingMs = scheduledDeadlineElapsed - SystemClock.elapsedRealtime()
        if (scheduledDeadlineElapsed > 0L && remainingMs > EXPIRY_TOLERANCE_MS) {
            schedule(targetTime, remainingMs)
            return
        }

        clearScheduled()
        Settings.sleepTargetTime = 0L
        Timber.d("Sleep timer finished")
        onStopPlayback()
    }

    private fun clearScheduled() {
        timerJob?.cancel()
        timerJob = null
        scheduledTargetTime = 0L
        scheduledDeadlineElapsed = 0L
        runCatching { alarmManager?.cancel(alarmPendingIntent) }
    }
}
