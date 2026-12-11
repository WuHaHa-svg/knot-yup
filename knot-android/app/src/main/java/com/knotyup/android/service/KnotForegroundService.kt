package com.knotyup.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.content.pm.ServiceInfo

/**
 * 群组前台服务：入群期间常驻，保 ws 连接不被系统冻结——
 * 后台靠它持续接收群消息，新剪贴板经悬浮通知告知（见 ClipboardNotification）。
 * 常驻通知内容：群组同步中；点击回到 App。退出/解散/被踢时停止。
 */
class KnotForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        // 持有部分唤醒锁：切后台后 CPU 冻结时仍能被网络事件唤醒，
        // 对抗 Flyme「FGS fgServices not-working → freeze UID」。
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "KnotYup::GroupSync"
        )?.apply { setReferenceCounted(false); acquire() }
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
        val isUpdate = intent?.getBooleanExtra(EXTRA_UPDATE, false) == true
        val notification = buildNotification(text)
        if (isUpdate) {
            // 更新已有通知（不重复 startForeground）
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notification)
        } else {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "KnotYup", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setShowBadge(false)
                description = "群组同步保活（切后台保持连接）"
            }
        )
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.knotyup.android.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("KnotYup")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            // 常驻通知每 10s 刷新内容（在线人数/时间）：只在首次显示时提醒一次，
            // 后续同 ID 更新不重复触发声音/振动/弹窗（否则用户开着声音会被每 10s 响一次）。
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(Notification.PRIORITY_DEFAULT)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "knotyup_sync"
        private const val NOTIF_ID = 1
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_UPDATE = "update"

        fun start(context: Context, text: String) {
            runCatching {
                context.startForegroundService(
                    Intent(context, KnotForegroundService::class.java)
                        .putExtra(EXTRA_TEXT, text)
                )
            }
        }

        /** 更新常驻通知内容（在线人数/时间）——让 FGS 显示为活动状态，避免被系统判 not-working 冻结。 */
        fun update(context: Context, text: String) {
            runCatching {
                context.startForegroundService(
                    Intent(context, KnotForegroundService::class.java)
                        .putExtra(EXTRA_TEXT, text)
                        .putExtra(EXTRA_UPDATE, true)
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KnotForegroundService::class.java)) }
        }
    }
}
