package com.example.service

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
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

/**
 * Foreground service keeping Android Provider signaling and userspace relay sockets
 * alive across background transitions while displaying an honest persistent notification.
 */
class NexlinkProviderService : Service() {

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      sendBroadcast(Intent(ACTION_STOP_BROADCAST).setPackage(packageName))
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
      return START_NOT_STICKY
    }

    val code = intent?.getStringExtra(EXTRA_SESSION_CODE) ?: "ACTIVE"
    val statusLine =
      intent?.getStringExtra(EXTRA_STATUS_TEXT)
        ?: "Session $code active • Encrypted WireGuard gateway"

    val notification = buildNotification(statusLine)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun buildNotification(contentText: String): Notification {
    val openIntent =
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
      }
    val openPending =
      PendingIntent.getActivity(
        this,
        0,
        openIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    val stopIntent = Intent(this, NexlinkProviderService::class.java).apply { action = ACTION_STOP }
    val stopPending =
      PendingIntent.getService(
        this,
        1,
        stopIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle("NEXLINK Provider Active")
      .setContentText(contentText)
      .setContentIntent(openPending)
      .setOngoing(true)
      .addAction(0, getString(R.string.action_stop_sharing), stopPending)
      .build()
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          "NEXLINK Sharing Session",
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = "Shows when NEXLINK internet sharing gateway or signaling is active"
        }
      manager.createNotificationChannel(channel)
    }
  }

  companion object {
    private const val CHANNEL_ID = "nexlink_sharing_channel"
    private const val NOTIFICATION_ID = 4102
    const val ACTION_START = "com.example.nexlink.START_SHARING"
    const val ACTION_STOP = "com.example.nexlink.STOP_SHARING"
    const val ACTION_STOP_BROADCAST = "com.example.nexlink.BROADCAST_STOP"
    const val EXTRA_SESSION_CODE = "session_code"
    const val EXTRA_STATUS_TEXT = "status_text"
  }
}
