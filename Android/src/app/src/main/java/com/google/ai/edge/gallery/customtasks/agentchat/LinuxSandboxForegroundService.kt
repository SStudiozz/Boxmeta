package com.google.ai.edge.gallery.customtasks.agentchat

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

/**
 * Keeps an explicitly approved Agent Linux session running when its Activity is
 * dismissed from Recents. Android/OEM process termination and Force stop can
 * still stop it; this is not a kernel-level process supervisor.
 */
internal class LinuxSandboxForegroundService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onCreate() {
    super.onCreate()
    val manager = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "Agent Linux session", NotificationManager.IMPORTANCE_LOW)
          .apply { description = "Shows when an approved Linux workspace session is running." }
      )
    }
    val stopIntent = PendingIntent.getService(
      this,
      NOTIFICATION_ID,
      Intent(this, LinuxSandboxForegroundService::class.java).setAction(ACTION_STOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val notification = Notification.Builder(this, CHANNEL_ID)
      .setContentTitle("Boxmeta Agent Linux")
      .setContentText("An approved Linux workspace session is running")
      .setSmallIcon(android.R.drawable.stat_notify_sync)
      .setCategory(Notification.CATEGORY_SERVICE)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop session", stopIntent)
      .build()
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
    val power = getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Boxmeta:AgentLinux")
      .apply {
        setReferenceCounted(false)
        acquire(4L * 60L * 60L * 1000L)
      }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      LinuxSandboxManager.stopSession()
      stopSelf(startId)
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    wakeLock = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    private const val CHANNEL_ID = "boxmeta_agent_linux"
    private const val NOTIFICATION_ID = 7315
    private const val ACTION_STOP = "com.box.gallery.action.STOP_AGENT_LINUX"

    fun start(context: Context) {
      val intent = Intent(context, LinuxSandboxForegroundService::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
      else context.startService(intent)
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, LinuxSandboxForegroundService::class.java))
    }
  }
}
