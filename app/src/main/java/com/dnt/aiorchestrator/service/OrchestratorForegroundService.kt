package com.dnt.aiorchestrator.service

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
import com.dnt.aiorchestrator.MainActivity

class OrchestratorForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val CHANNEL_PROGRESS_ID = "ai_orchestrator_channel"
        private const val CHANNEL_ALERT_ID = "ai_orchestrator_alert_channel"
        private const val NOTIF_PROGRESS_ID = 4101
        private const val NOTIF_ALERT_ID = 4102
        private const val NOTIF_ROUND_BASE_ID = 4200
        private const val EXTRA_STATUS = "extra_status"
        private const val EXTRA_PROGRESS = "extra_progress"

        fun startOrUpdate(context: Context, statusText: String, progress: Int = -1) {
            val intent = Intent(context, OrchestratorForegroundService::class.java).apply {
                putExtra(EXTRA_STATUS, statusText)
                putExtra(EXTRA_PROGRESS, progress)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OrchestratorForegroundService::class.java))
        }

        fun pushRoundNotification(context: Context, cycle: Int, maxCycles: Int, summary: String) {
            pushNotificationInternal(
                context = context,
                notifId = NOTIF_ROUND_BASE_ID + (cycle % 20),
                title = "Gemini Flow — Xong Vòng $cycle/$maxCycles",
                message = summary.ifBlank { "Đã hoàn thành vòng $cycle, đang chuyển sang bước tiếp theo." }
            )
        }

        fun pushAlert(context: Context, title: String, message: String) {
            pushNotificationInternal(
                context = context,
                notifId = NOTIF_ALERT_ID,
                title = title,
                message = message
            )
        }

        private fun pushNotificationInternal(context: Context, notifId: Int, title: String, message: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val alertChannel = NotificationChannel(
                    CHANNEL_ALERT_ID,
                    "Thông báo mỗi vòng & Hoàn tất",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Thông báo đẩy sau mỗi vòng lặp, khi hoàn tất dự án, có lỗi hoặc bản cập nhật mới"
                    enableVibration(true)
                }
                nm.createNotificationChannel(alertChannel)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(context, notifId, openIntent, piFlags)

            val notif = NotificationCompat.Builder(context, CHANNEL_ALERT_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            nm.notify(notifId, notif)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        acquireWakeLockSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireWakeLockSafe()
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "Đang điều phối Đa-AI tự động..."
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
        val notification = buildProgressNotification(status, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLockSafe()
        super.onDestroy()
    }

    private fun acquireWakeLockSafe() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GeminiFlow:LoopWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(3 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLockSafe() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
    }

    private fun buildProgressNotification(status: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val parts = status.split(": ", limit = 2)
        val phaseHead = if (parts.size == 2) parts[0].trim() else ""
        val bodyText = if (parts.size == 2) parts[1].trim() else status
        val title = when {
            phaseHead.isNotBlank() && progress in 0..100 -> "$phaseHead • $progress%"
            progress in 0..100 -> "Gemini Flow • $progress%"
            else -> "Gemini Flow - DNT"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)

        if (progress in 0..100) {
            builder.setProgress(100, progress, false)
        } else {
            builder.setProgress(100, 0, true)
        }
        return builder.build()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "Tiến độ điều phối Đa-AI",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(progressChannel)

            val alertChannel = NotificationChannel(
                CHANNEL_ALERT_ID,
                "Thông báo mỗi vòng & Hoàn tất",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
            }
            nm.createNotificationChannel(alertChannel)
        }
    }
}
