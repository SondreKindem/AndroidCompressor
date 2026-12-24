package dev.compressor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RunState(val mode: Mode = Mode.IMAGES, val running: Boolean = false, val stopping: Boolean = false, val message: String? = null)

/** Keeps a run alive in the background. All progress lives in the database, so a run can stop at any point. */
class CompressionService : Service() {
    private val app get() = application as App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var run: Job? = null
    @Volatile private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            if (run?.isActive == true) _state.update { it.copy(stopping = true) } else stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Compression progress", NotificationManager.IMPORTANCE_LOW)
        )
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(null, null),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        if (run?.isActive == true) return START_NOT_STICKY
        val mode = if (intent?.getStringExtra(EXTRA_MODE) == Mode.VIDEOS.name) Mode.VIDEOS else Mode.IMAGES
        stopRequested = false
        _state.value = RunState(mode, running = true)
        run = scope.launch { runQueue(mode) }
        return START_NOT_STICKY
    }

    private suspend fun runQueue(mode: Mode) {
        val dao = app.workspace(mode).dao
        val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "compressor:run")
        @Suppress("WakelockTimeout") // Released in finally. A run may take many hours.
        wakeLock.acquire()
        val progress = scope.launch {
            dao.totals().conflate().collect {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(mode, it))
                delay(1000)
            }
        }
        val failure = AtomicReference<String>()
        try {
            app.recovery.join()
            val (workers, process) = if (mode == Mode.IMAGES) imageWork() else videoWork()
            coroutineScope {
                repeat(workers) {
                    launch(Dispatchers.IO) {
                        while (!stopRequested) {
                            // Never cancelled halfway: that would leave an item marked as running.
                            val worked = withContext(NonCancellable) {
                                val item = dao.claimNext() ?: return@withContext false
                                try {
                                    process(item)
                                } catch (e: StorageFullException) {
                                    failure.set("Stopped: storage is full. Free some space, then start again.")
                                    stopRequested = true
                                }
                                true
                            }
                            if (!worked) break
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure.set("Stopped: ${e.message ?: e}")
        } finally {
            progress.cancel()
            wakeLock.release()
            _state.value = RunState(mode, message = failure.get())
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun imageWork(): Work {
        val settings = app.settings.settings.value
        val cores = Runtime.getRuntime().availableProcessors()
        // JPEG XL encodes use several threads each, WebP uses one.
        val workers = if (settings.format == Format.JXL) (cores / 3).coerceIn(1, 3) else (cores - 2).coerceIn(1, 6)
        return Work(workers) { app.processor.process(it, settings) }
    }

    /** One at a time: a single video already keeps every core or the encoder chip busy. */
    private fun videoWork(): Work {
        val settings = app.videoSettings.settings.value
        return Work(1) { app.videoProcessor.process(it, settings) { if (stopRequested) throw StoppedException() } }
    }

    private data class Work(val workers: Int, val process: suspend (Item) -> Unit)

    private fun notification(mode: Mode?, totals: List<StatusTotal>?): Notification {
        val total = totals?.sumOf { it.count } ?: 0
        val left = totals?.filter { it.status <= Status.RUNNING }?.sumOf { it.count } ?: 0
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, CompressionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (mode == Mode.VIDEOS) "Compressing videos" else "Compressing images")
            .setContentText(if (totals == null) null else "${total - left} of $total")
            .setProgress(total, total - left, totals == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "progress"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val EXTRA_MODE = "mode"
        private val _state = MutableStateFlow(RunState())
        val state = _state.asStateFlow()

        fun start(context: Context, mode: Mode) = ContextCompat.startForegroundService(
            context, Intent(context, CompressionService::class.java).putExtra(EXTRA_MODE, mode.name),
        )

        fun stop(context: Context) {
            context.startService(Intent(context, CompressionService::class.java).setAction(ACTION_STOP))
        }

        fun dismissMessage() { _state.value = _state.value.copy(message = null) }
    }
}
