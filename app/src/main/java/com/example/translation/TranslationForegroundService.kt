package com.example.translation

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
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
import android.util.Log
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android 14-16 & HyperOS/MIUI compatible Foreground Service (`dataSync`) that keeps manga
 * translation alive when the user switches apps or locks the screen, updating a silent ongoing
 * progress notification ("Translating: <ChapterTitle>", "Page X / Y", progress bar, Pause action)
 * and automatically stopping as soon as the queue finishes, pauses, or is canceled.
 */
class TranslationForegroundService : Service() {

    companion object {
        private const val TAG = "TranslationFgService"
        private const val CHANNEL_PROGRESS_ID = "komatl_manga_translation_progress"
        private const val CHANNEL_ALERTS_ID = "komatl_translation_alerts"
        private const val NOTIFICATION_ID = 4101
        private const val RESULT_NOTIFICATION_ID = 4102

        const val ACTION_START = "com.rahuldebnath.komatl.action.TRANSLATION_START"
        const val ACTION_PAUSE = "com.rahuldebnath.komatl.action.TRANSLATION_PAUSE"
        const val ACTION_CANCEL = "com.rahuldebnath.komatl.action.TRANSLATION_CANCEL"

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, TranslationForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    Log.w(TAG, "Foreground service start blocked by OS background restrictions", e)
                } else {
                    Log.w(TAG, "Unable to start TranslationForegroundService", e)
                }
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: Job? = null
    private var isInForeground = false
    private var sawRunning = false
    private var lastChapterTitle: String? = null
    private var lastTotalPages: Int = 0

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
                ColorMergeEngine.cancel()
                MangaImageEnhancer.cancelChapterEnhance()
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
                ColorMergeEngine.cancel()
                MangaImageEnhancer.cancelChapterEnhance()
                stopForegroundCleanly()
                cancelAlertNotification()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // Immediately promote to foreground with FOREGROUND_SERVICE_TYPE_DATA_SYNC so Android 14-16
        // and HyperOS/MIUI never kill the process or throw ForegroundServiceDidNotStartInTimeException.
        val initialQueue = TranslationQueueManager.state.value
        val initialMerge = ColorMergeEngine.state.value
        val initialEnhance = MangaImageEnhancer.chapterState.value
        val initialNotif = when {
            initialQueue.isRunning -> buildProgressNotification(initialQueue)
            initialMerge.isRunning -> buildColorMergeNotification(initialMerge)
            initialEnhance.isRunning -> buildChapterEnhanceNotification(initialEnhance)
            else -> buildProgressNotification(initialQueue)
        }
        val startedForeground = promoteToForeground(initialNotif)
        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!initialQueue.isRunning &&
            !initialMerge.isRunning &&
            !initialEnhance.isRunning &&
            !sawRunning
        ) {
            stopForegroundCleanly()
            stopSelf()
            return START_NOT_STICKY
        }

        startObservingQueue()
        return START_NOT_STICKY
    }

    /**
     * Android 15+ (API 35+) `dataSync` foreground service time-limit safeguard: pause cleanly
     * and tear down the foreground service before the OS terminates the process.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground dataSync timeout reached — pausing jobs cleanly")
        TranslationQueueManager.pause()
        ColorMergeEngine.cancel()
        MangaImageEnhancer.cancelChapterEnhance()
        stopForegroundCleanly()
        stopSelf()
    }

    private fun startObservingQueue() {
        if (collectorJob?.isActive == true) return
        collectorJob = serviceScope.launch {
            combine(
                TranslationQueueManager.state,
                ColorMergeEngine.state,
                MangaImageEnhancer.chapterState
            ) { queueState, mergeState, enhanceState ->
                Triple(queueState, mergeState, enhanceState)
            }.collect { (state, mergeState, enhanceState) ->
                if (state.isRunning) {
                    sawRunning = true
                    if (!state.activeChapterTitle.isNullOrBlank()) {
                        lastChapterTitle = state.activeChapterTitle
                    }
                    if (state.totalPages > 0) {
                        lastTotalPages = state.totalPages
                    }
                    updateProgressNotification(state)
                } else if (mergeState.isRunning) {
                    sawRunning = true
                    if (!mergeState.coloredChapterTitle.isNullOrBlank()) {
                        lastChapterTitle = mergeState.coloredChapterTitle
                    }
                    if (mergeState.totalPages > 0) {
                        lastTotalPages = mergeState.totalPages
                    }
                    updateColorMergeNotification(mergeState)
                } else if (enhanceState.isRunning) {
                    sawRunning = true
                    if (!enhanceState.chapterTitle.isNullOrBlank()) {
                        lastChapterTitle = enhanceState.chapterTitle
                    }
                    if (enhanceState.totalPages > 0) {
                        lastTotalPages = enhanceState.totalPages
                    }
                    updateChapterEnhanceNotification(enhanceState)
                } else {
                    stopForegroundCleanly()
                    if (sawRunning) {
                        when {
                            enhanceState.isCompleted -> {
                                postAlertNotification(
                                    title = getString(R.string.notif_enhance_done_title),
                                    text = getString(
                                        R.string.notif_enhance_done_chapter,
                                        enhanceState.chapterTitle ?: lastChapterTitle.orEmpty(),
                                        enhanceState.enhancedPages
                                    )
                                )
                            }

                            mergeState.isCompleted -> {
                                postAlertNotification(
                                    title = getString(R.string.notif_merge_done_title),
                                    text = getString(
                                        R.string.notif_merge_done_chapter,
                                        mergeState.coloredChapterTitle ?: lastChapterTitle.orEmpty(),
                                        mergeState.mergedPages
                                    )
                                )
                            }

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
                    }
                    stopSelf()
                }
            }
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            isInForeground = true
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.w(TAG, "startForeground denied by OS restriction", e)
            } else {
                Log.w(TAG, "Failed to enter foreground state", e)
            }
            false
        }
    }

    private fun stopForegroundCleanly() {
        if (isInForeground) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            isInForeground = false
        }
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
    }

    private fun updateProgressNotification(state: QueueEngineState) {
        if (!canPostNotifications()) return
        val notification = buildProgressNotification(state)
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked while running
        }
    }

    private fun updateColorMergeNotification(state: ColorMergeState) {
        if (!canPostNotifications()) return
        val notification = buildColorMergeNotification(state)
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked while running
        }
    }

    private fun buildColorMergeNotification(state: ColorMergeState): Notification {
        val chapterTitle = state.coloredChapterTitle?.takeIf { it.isNotBlank() }
        val title = if (chapterTitle != null) {
            getString(R.string.notif_merging_chapter_title, chapterTitle)
        } else {
            getString(R.string.notif_merging_default_title)
        }
        val total = state.totalPages.coerceAtLeast(0)
        val completed = state.currentPage.coerceIn(0, total)
        val contentText = state.statusMessage.ifBlank {
            if (total > 0) "Merging page ${(completed + 1).coerceAtMost(total)} / $total" else "Preparing merge…"
        }

        val openPendingIntent = buildOpenAppPendingIntent()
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

    private fun updateChapterEnhanceNotification(state: ChapterEnhanceState) {
        if (!canPostNotifications()) return
        val notification = buildChapterEnhanceNotification(state)
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked while running
        }
    }

    private fun buildChapterEnhanceNotification(state: ChapterEnhanceState): Notification {
        val chapterTitle = state.chapterTitle?.takeIf { it.isNotBlank() }
        val title = if (chapterTitle != null) {
            if (state.usedAiModel) {
                getString(R.string.notif_ai_upscaling_chapter_title, chapterTitle)
            } else {
                getString(R.string.notif_enhancing_chapter_title, chapterTitle)
            }
        } else {
            getString(R.string.notif_ai_upscaling_default_title)
        }

        val total = state.totalPages.coerceAtLeast(0)
        val completed = state.currentPage.coerceIn(0, total)
        val contentText = state.statusMessage.ifBlank {
            if (total > 0) "AI Upscaling page $completed / $total…" else "Initializing AI Upscaler…"
        }

        val openPendingIntent = buildOpenAppPendingIntent()
        val cancelPendingIntent = buildActionPendingIntent(ACTION_CANCEL, 203)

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
                    state.statusMessage.contains("overloaded", ignoreCase = true) ||
                    state.statusMessage.contains("Falling back", ignoreCase = true) ||
                    state.statusMessage.contains("Switching", ignoreCase = true) ||
                    state.statusMessage.contains("GroqCloud", ignoreCase = true) ||
                    state.statusMessage.contains("Cloudflare", ignoreCase = true) ||
                    state.statusMessage.contains("Sarvam", ignoreCase = true) ||
                    state.statusMessage.contains("OpenRouter", ignoreCase = true) ||
                    state.statusMessage.contains("high demand", ignoreCase = true) -> {
                    val detail = state.statusMessage.substringAfter(": ", state.statusMessage)
                    "Page $activePage / $total • $detail"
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
            setSound(null, null)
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
        stopForegroundCleanly()
        collectorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
