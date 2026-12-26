package io.github.parsainnerd.filemanager

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while a long operation runs and shows it in a
 * notification. The work itself runs in [FileOps].
 */
class OperationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var lastStart = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == ACTION_CANCEL) {
            FileOps.cancel()
            // A tap on an old notification must not leave the service behind.
            if (watcher == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, localizedContext(this).getString(R.string.notification_channel_operations), NotificationManager.IMPORTANCE_LOW),
        )
        manager.cancel(RESULT_ID)
        val first = running(FileOps.operation)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(PROGRESS_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_ID, first)
        }
        if (watcher == null) watcher = scope.launch { watch() }
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private suspend fun watch() {
        // A foreground service alone does not keep the CPU on with the screen off.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "files:operation")
            .apply { acquire() }
        var shown: List<Any?> = emptyList()
        while (true) {
            val operation = FileOps.operation ?: break
            val state = listOf(
                operation,
                operation.cancelling,
                operation.progress?.percent(),
                operation.progress?.current,
            )
            if (state != shown) {
                shown = state
                manager.notify(PROGRESS_ID, running(operation))
            }
            // About three updates a second at most.
            delay(300)
        }
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        FileOps.outcome?.let {
            val done = builder()
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(it)
                .setAutoCancel(true)
                .setTimeoutAfter(10_000)
                .build()
            manager.notify(RESULT_ID, done)
            FileOps.outcome = null
        }
        watcher = null
        stopSelf(lastStart)
    }

    private fun builder(): Notification.Builder {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return Notification.Builder(this, CHANNEL).setContentIntent(
            PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE),
        )
    }

    private fun running(operation: Operation?): Notification {
        val progress = operation?.progress
        val percent = progress?.percent()
        val builder = builder()
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(
                when {
                    operation == null -> localizedContext(this).getString(R.string.op_finishing)
                    operation.cancelling -> localizedContext(this).getString(R.string.op_cancelling)
                    percent == null -> operation.label
                    else -> "${operation.label} $percent%"
                },
            )
            .setContentText(progress?.current)
            .setProgress(100, percent ?: 0, percent == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (operation?.token != null && !operation.cancelling) {
            val cancel = PendingIntent.getService(
                this,
                1,
                Intent(this, OperationService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(null, localizedContext(this).getString(R.string.action_cancel), cancel).build(),
            )
        }
        return builder.build()
    }

    /** Android 15+ limits how long a data sync service may run each day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        FileOps.cancel()
        stopSelf()
    }

    private fun release() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    override fun onDestroy() {
        scope.cancel()
        release()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "operations"
        const val ACTION_CANCEL = "cancel"
        const val PROGRESS_ID = 1
        const val RESULT_ID = 2
    }
}
