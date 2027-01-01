package dev.runmeet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/** Keeps the user-visible foreground lifecycle alive while MediaProjection is active. */
class ProjectionService : Service() {
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "屏幕共享", NotificationManager.IMPORTANCE_LOW)
        )
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("RunMeet")
            .setContentText("正在共享屏幕")
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, 32 /* FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION */)
        else startForeground(ID, notification)
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object { private const val CHANNEL = "runmeet_projection"; private const val ID = 4107 }
}
