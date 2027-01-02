package com.google.ai.edge.gallery.ui.llmchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** In-process signal used by the active chat ViewModel when the notification Stop action is tapped. */
internal object InferenceForegroundServiceSignals {
  private val mutableStopRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
  val stopRequests = mutableStopRequests.asSharedFlow()

  fun requestStop() {
    mutableStopRequests.tryEmit(Unit)
  }
}

/**
 * Keeps user-started on-device inference running while the app is backgrounded.
 * The service does not own the model; the active ViewModel still owns and controls inference.
 * Force stop, process death, or clearing the ViewModel can still end the work.
 */
internal class InferenceForegroundService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onCreate() {
    super.onCreate()
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(CHANNEL_ID, "On-device inference", NotificationManager.IMPORTANCE_LOW)
        .apply { description = "Shows when a user-started local model response is running." }
    )
    startForegroundWithNotification(buildNotification(""))
    val power = getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Boxmeta:LocalInference")
      .apply {
        setReferenceCounted(false)
        acquire(4L * 60L * 60L * 1000L)
      }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      InferenceForegroundServiceSignals.requestStop()
      stopSelf(startId)
      return START_NOT_STICKY
    }
    val modelName = intent?.getStringExtra(EXTRA_MODEL_NAME).orEmpty()
    getSystemService(NotificationManager::class.java)
      .notify(NOTIFICATION_ID, buildNotification(modelName))
    return START_NOT_STICKY
  }

  private fun buildNotification(modelName: String): Notification {
    val stopIntent = PendingIntent.getService(
      this,
      NOTIFICATION_ID,
      Intent(this, InferenceForegroundService::class.java).setAction(ACTION_STOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val text = if (modelName.isBlank()) {
      "Your response is continuing while you use another app."
    } else {
      "Generating with " + modelName.take(80) + " · continues in the background"
    }
    return Notification.Builder(this, CHANNEL_ID)
      .setContentTitle("Boxmeta is generating")
      .setContentText(text)
      .setSmallIcon(android.R.drawable.stat_notify_sync)
      .setCategory(Notification.CATEGORY_PROGRESS)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .addAction(
        android.R.drawable.ic_menu_close_clear_cancel,
        "Stop",
        stopIntent,
      )
      .build()
  }

  private fun startForegroundWithNotification(notification: Notification) {
    startForeground(
      NOTIFICATION_ID,
      notification,
      ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
    )
  }

  override fun onDestroy() {
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    wakeLock = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    private const val CHANNEL_ID = "boxmeta_local_inference"
    private const val NOTIFICATION_ID = 7316
    private const val ACTION_STOP = "com.box.gallery.action.STOP_LOCAL_INFERENCE"
    private const val EXTRA_MODEL_NAME = "model_name"

    fun start(context: Context, modelName: String) {
      val intent = Intent(context, InferenceForegroundService::class.java)
        .putExtra(EXTRA_MODEL_NAME, modelName)
      context.startForegroundService(intent)
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, InferenceForegroundService::class.java))
    }
  }
}
