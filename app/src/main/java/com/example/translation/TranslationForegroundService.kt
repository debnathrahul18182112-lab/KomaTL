package com.example.translation

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service (dataSync) that keeps manga translation running smoothly even when KomaTL
 * is minimized, showing live page-by-page progress ("Page 14/45 translating…") with Pause/Cancel
 * controls in the Android status bar and a completion notification once finished.
 */
class TranslationForegroundService : Service() {

    companion object {
        private const val CHANNEL_PROGRESS_ID = "komatl_translation_progress"
        private const val CHANNEL_ALERTS_ID = "komatl_translation_alerts"
        private const val PROGRESS_NOTIFICATION_ID = 4101
        private const val RESULT_NOTIFICATION_ID = 4102

        const val ACTION_START = "com.rahuldebnath.komatl.action.TRANSLATION_START"
        const val ACTION_PAUSE = "com.rahuldebnath.komatl.action.TRANSLATION_PAUSE"
        const val ACTION_CANCEL = "com.rahuldebnath.komatl.action.TRANSLATION_CANCEL"

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, TranslationForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(appContext, intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: Job? = null
    private var isInForeground = false
    private var sawRunning = false
    private var lastChapterTitle: String? = null
    private var lastTotalPages: Int = 0
    private var lastTranslatedPages: Int = 0

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannels()

        when (intent?.action) {
            ACTION_PAUSE -> {
                TranslationQueueManager.pause()
                stopForegroundCleanly()
                postAlertNotification(
                    title = getString(R.string.notif_translation_paused_title),
                    text = lastChapterTitle?.let {
                        getString(R.string.notif_translation_paused_chapter, it)
                    } ?: getString(R.string.notif_translation_paused_generic)
                )
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_CANCEL -> {
                TranslationQueueManager.cancel()
                stopForegroundCleanly()
                cancelAlertNotification()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // Promote immediately to foreground so Android never throws ForegroundServiceDidNotStartInTimeException
        val initialState = TranslationQueueManager.state.value
        promoteToForeground(buildProgressNotification(initialState))

        if (!initialState.isRunning && !sawRunning) {
            // Queue may already have finished before the service started
            stopForegroundCleanly()
            stopSelf()
            return START_NOT_STICKY
        }

        startObservingQueue()
        return START_NOT_STICKY
    }

    private fun startObservingQueue() {
        if (collectorJob?.isActive == true) return
        collectorJob = serviceScope.launch {
            TranslationQueueManager.state.collect { state ->
                if (state.isRunning) {
                    sawRunning = true
                    if (!state.activeChapterTitle.isNullOrBlank()) {
                        lastChapterTitle = state.activeChapterTitle
                    }
                    if (state.totalPages > 0) {
                        lastTotalPages = state.totalPages
                        lastTranslatedPages = state.currentPage
                    }
                    updateProgressNotification(state)
                } else if (sawRunning) {
                    stopForegroundCleanly()
                    when {
                        !state.lastError.isNullOrBlank() -> {
                            postAlertNotification(
                                title = getString(R.string.notif_translation_error_title),
                                text = state.lastError
                            )
                        }

                        state.isPaused -> {
                            postAlertNotification(
                                title = getString(R.string.notif_translation_paused_title),
                                text = lastChapterTitle?.let {
                                    getString(R.string.notif_translation_paused_chapter, it)
                                } ?: getString(R.string.notif_translation_paused_generic)
                            )
                        }

                        state.statusMessage.contains("finished", ignoreCase = true) -> {
                            val finishedText = if (!lastChapterTitle.isNullOrBlank() && lastTotalPages > 0) {
                                getString(
                                    R.string.notif_translation_done_chapter,
                                    lastChapterTitle,
                                    lastTotalPages
                                )
                            } else {
                                getString(R.string.notif_translation_done_generic)
                            }
                            postAlertNotification(
                                title = getString(R.string.notif_translation_done_title),
                                text = finishedText
                            )
                        }
                    }
                    stopSelf()
                }
            }
        }
    }

    private fun promoteToForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, PROGRESS_NOTIFICATION_ID, notification, fgsType)
        isInForeground = true
    }

    private fun stopForegroundCleanly() {
        if (isInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
        }
        NotificationManagerCompat.from(this).cancel(PROGRESS_NOTIFICATION_ID)
    }

    private fun updateProgressNotification(state: QueueEngineState) {
        if (!canPostNotifications()) return
        val notification = buildProgressNotification(state)
        try {
            NotificationManagerCompat.from(this).notify(PROGRESS_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked while running
        }
    }

    private fun postAlertNotification(title: String, text: String) {
        if (!canPostNotifications()) return
        val openIntent = buildOpenAppPendingIntent()
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        try {
            NotificationManagerCompat.from(this).notify(RESULT_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission not granted
        }
    }

    private fun cancelAlertNotification() {
        NotificationManagerCompat.from(this).cancel(RESULT_NOTIFICATION_ID)
    }

    private fun buildProgressNotification(state: QueueEngineState): Notification {
        val chapterTitle = state.activeChapterTitle?.takeIf { it.isNotBlank() }
        val title = if (chapterTitle != null) {
            getString(R.string.notif_translating_chapter_title, chapterTitle)
        } else {
            getString(R.string.notif_translating_default_title)
        }

        val total = state.totalPages.coerceAtLeast(0)
        val completed = state.currentPage.coerceIn(0, total)
        val contentText = if (total > 0) {
            val activePage = (completed + 1).coerceAtMost(total)
            when {
                state.statusMessage.contains("Rate limit", ignoreCase = true) ||
                    state.statusMessage.contains("Retrying", ignoreCase = true) ||
                    state.statusMessage.contains("high demand", ignoreCase = true) -> {
                    val detail = state.statusMessage.substringAfter(": ", state.statusMessage)
                    "Page $activePage/$total • $detail"
                }

                state.statusMessage.contains("Typesetting", ignoreCase = true) -> {
                    getString(R.string.notif_page_typesetting, activePage, total)
                }

                else -> {
                    getString(R.string.notif_page_translating, activePage, total)
                }
            }
        } else {
            state.statusMessage.ifBlank { getString(R.string.notif_preparing_translation) }
        }

        val openPendingIntent = buildOpenAppPendingIntent()
        val pausePendingIntent = buildActionPendingIntent(ACTION_PAUSE, 201)
        val cancelPendingIntent = buildActionPendingIntent(ACTION_CANCEL, 202)

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.queue_pause), pausePendingIntent)
            .addAction(0, getString(R.string.queue_cancel), cancelPendingIntent)

        if (total > 0) {
            val pct = ((completed * 100) / total).coerceIn(0, 100)
            builder.setProgress(total, completed, false)
            builder.setSubText("$pct%")
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun buildOpenAppPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            100,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, TranslationForegroundService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS_ID,
            getString(R.string.notif_channel_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_progress_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            getString(R.string.notif_channel_alerts_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.notif_channel_alerts_desc)
        }

        manager.createNotificationChannel(progressChannel)
        manager.createNotificationChannel(alertsChannel)
    }

    private fun canPostNotifications(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    override fun onDestroy() {
        collectorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
