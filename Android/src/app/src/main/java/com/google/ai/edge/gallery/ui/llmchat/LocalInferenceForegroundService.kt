package com.google.ai.edge.gallery.ui.llmchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps user-requested on-device inference alive while the app is backgrounded.
 *
 * This raises process importance and holds a bounded partial wake lock. It does
 * not make inference resumable after process death or survive Force stop.
 */
internal class LocalInferenceForegroundService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onCreate() {
    super.onCreate()
    val manager = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "Local AI generation", NotificationManager.IMPORTANCE_LOW)
          .apply {
            description = "Shows when Boxmeta is generating a local AI response."
          }
      )
    }

    val notification = Notification.Builder(this, CHANNEL_ID)
      .setContentTitle("Boxmeta is generating")
      .setContentText("Local AI generation continues while you use another app.")
      .setSmallIcon(android.R.drawable.stat_notify_sync)
      .setCategory(Notification.CATEGORY_SERVICE)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()

    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }

    val power = getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Boxmeta:LocalInference")
      .apply {
        setReferenceCounted(false)
        acquire(MAX_WAKE_LOCK_MS)
      }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

  override fun onDestroy() {
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    wakeLock = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    private const val CHANNEL_ID = "boxmeta_local_inference"
    private const val NOTIFICATION_ID = 7316
    private const val MAX_WAKE_LOCK_MS = 4L * 60L * 60L * 1000L

    fun start(context: Context) {
      val intent = Intent(context, LocalInferenceForegroundService::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, LocalInferenceForegroundService::class.java))
    }
  }
}
