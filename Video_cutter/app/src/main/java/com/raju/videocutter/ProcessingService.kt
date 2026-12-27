package com.raju.videocutter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class ProcessingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var processor: VideoProcessor
    private var workerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        processor = VideoProcessor(applicationContext)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                pauseProcessing()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startProcessing()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startProcessing() {
        if (workerJob?.isActive == true) return

        processor.resetCancel()
        acquireWakeLock()

        val initialNotif = buildNotification("Starting queue...", "Preparing videos", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNotif)
        }

        workerJob = serviceScope.launch {
            try {
                runQueueLoop()
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun pauseProcessing() {
        processor.cancelCurrent()
        workerJob?.cancel()
        workerJob = null
        releaseWakeLock()

        val (pending, done, total) = QueueStore.counts(this)
        ProcessingStateHolder.state.update { s ->
            s.copy(
                running = false,
                paused = pending > 0,
                pendingCount = pending,
                completedCount = done,
                totalCount = total,
                currentDetail = "Paused — progress & pending queue saved",
                logs = (listOf("Paused by user ($pending remaining)") + s.logs).take(120)
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun runQueueLoop() {
        while (true) {
            if (processor.isCancelled()) break

            val pending = QueueStore.pendingJobsLargestFirst(this)
            val (_, doneSoFar, totalAll) = QueueStore.counts(this)

            if (pending.isEmpty()) {
                ProcessingStateHolder.state.update { s ->
                    s.copy(
                        running = false,
                        paused = false,
                        currentFileName = "",
                        currentMode = null,
                        currentDetail = "All queued videos finished!",
                        currentPercent = 100,
                        completedCount = doneSoFar,
                        totalCount = totalAll,
                        pendingCount = 0,
                        finishedAll = true
                    )
                }
                updateNotification("Video_cutter complete", "$doneSoFar video(s) finished", 100)
                break
            }

            val job = pending.first()
            val inputFile = File(job.inputPath)

            // If file was moved/deleted externally, skip and move to next largest video
            if (!inputFile.exists()) {
                QueueStore.updateJobStatus(this, job.id, JobStatus.SKIPPED, "File missing")
                val (pNow, dNow, tNow) = QueueStore.counts(this)
                ProcessingStateHolder.state.update { s ->
                    s.copy(
                        completedCount = dNow,
                        totalCount = tNow,
                        pendingCount = pNow,
                        logs = (listOf("Skipped (missing): ${job.fileName}") + s.logs).take(120)
                    )
                }
                continue
            }

            ProcessingStateHolder.state.update { s ->
                s.copy(
                    running = true,
                    paused = false,
                    finishedAll = false,
                    currentFileName = job.fileName,
                    currentMode = job.mode,
                    currentDetail = "Starting ${job.mode.label}...",
                    currentPercent = 0,
                    completedCount = doneSoFar,
                    totalCount = totalAll,
                    pendingCount = pending.size
                )
            }

            var lastNotifPct = -5
            updateNotification(
                "Video_cutter (${doneSoFar + 1}/$totalAll)",
                "0% • ${job.mode.label} • ${job.fileName}",
                0
            )

            try {
                val finalOut = processor.processJob(
                    job = job,
                    onDetail = { detail ->
                        ProcessingStateHolder.state.update { it.copy(currentDetail = detail) }
                    },
                    onProgress = { pct ->
                        ProcessingStateHolder.state.update { it.copy(currentPercent = pct) }
                        if (pct - lastNotifPct >= 2 || pct == 100) {
                            lastNotifPct = pct
                            updateNotification(
                                "Video_cutter (${doneSoFar + 1}/$totalAll)",
                                "$pct% • ${job.mode.label} • ${job.fileName}",
                                pct
                            )
                        }
                    }
                )

                QueueStore.updateJobStatus(this, job.id, JobStatus.DONE, "Saved: ${finalOut.name}")
                val (pNow, dNow, tNow) = QueueStore.counts(this)
                val outSize = formatBytes(finalOut.length())
                val inSize = formatBytes(job.fileSizeBytes)
                ProcessingStateHolder.state.update { s ->
                    s.copy(
                        currentPercent = 100,
                        completedCount = dNow,
                        totalCount = tNow,
                        pendingCount = pNow,
                        logs = (listOf("Done [${job.mode.label}]: ${finalOut.name} ($inSize -> $outSize)") + s.logs).take(120)
                    )
                }
            } catch (_: CancellationException) {
                // Keep job PENDING so Resume picks up cleanly
                val (pNow, dNow, tNow) = QueueStore.counts(this)
                ProcessingStateHolder.state.update { s ->
                    s.copy(
                        running = false,
                        paused = true,
                        completedCount = dNow,
                        totalCount = tNow,
                        pendingCount = pNow,
                        currentDetail = "Paused on ${job.fileName}"
                    )
                }
                break
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                QueueStore.updateJobStatus(this, job.id, JobStatus.FAILED, msg)
                val (pNow, dNow, tNow) = QueueStore.counts(this)
                ProcessingStateHolder.state.update { s ->
                    s.copy(
                        completedCount = dNow,
                        totalCount = tNow,
                        pendingCount = pNow,
                        logs = (listOf("Failed (original kept): ${job.fileName} — $msg") + s.logs).take(120)
                    )
                }
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoCutter::ProcessingWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(6 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Video Processing",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress while Video_cutter cuts or compresses videos in the background"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_PROGRESS, true)
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, ProcessingService::class.java).apply {
            action = ACTION_PAUSE
        }
        val pausePending = PendingIntent.getService(
            this,
            1,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_cut),
            "Pause",
            pausePending
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_cut)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .setContentIntent(openPending)
            .addAction(pauseAction)
            .build()
    }

    private fun updateNotification(title: String, text: String, progress: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, progress))
    }

    override fun onDestroy() {
        processor.cancelCurrent()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.raju.videocutter.ACTION_START"
        const val ACTION_PAUSE = "com.raju.videocutter.ACTION_PAUSE"
        const val EXTRA_OPEN_PROGRESS = "open_progress"
        private const val CHANNEL_ID = "video_cutter_processing"
        private const val NOTIFICATION_ID = 4041
    }
}
