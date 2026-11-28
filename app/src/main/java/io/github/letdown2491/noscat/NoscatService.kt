package io.github.letdown2491.noscat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlin.concurrent.thread

/**
 * Foreground service that owns the client's lifetime while the app is not on
 * screen: without it Android kills the UDP sockets as soon as the app is
 * backgrounded and every tunnel drops. Runs while the device is in a mesh
 * and not disconnected ([startIfWanted]); Disconnect stops it.
 *
 * Its type is dataSync, which Android 15 allows six hours a day: at the
 * limit the system calls [onTimeout], and the service stops (the client
 * keeps running while the process lives). Opening the app starts it again.
 */
class NoscatService : Service() {
    override fun onCreate() {
        super.onCreate()
        // A sticky restart while the app is in the background, or after
        // Android 15's daily time for this type ran out, may not go to the
        // foreground (ForegroundServiceStartNotAllowedException, or a
        // SecurityException): stop instead of crashing the app. Opening
        // the app starts the service again.
        val foreground = runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
        if (foreground.isFailure) {
            ClientHolder.logLine("background service not allowed now: ${foreground.exceptionOrNull()}")
            stopSelf()
            return
        }
        ClientHolder.init(this)
        thread(name = "noscat-service-start") {
            ClientHolder.startFromPrefs(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    // Android 15: the daily time for this type is used up. Stop now (not
    // stopping in time crashes the app).
    override fun onTimeout(startId: Int, fgsType: Int) {
        ClientHolder.logLine("foreground time used up for today; open the app to run in the background again")
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Mesh connection",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        // Tapping it opens the app.
        val open = android.app.PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Noscat")
            .setContentText("keeping your mesh connection alive")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "noscat-service"
        private const val NOTIFICATION_ID = 1

        /** Start it when the device is in a mesh and not disconnected;
         * whether it was wanted. Call while the app is visible (Android
         * refuses a foreground service started from the background). */
        fun startIfWanted(context: Context): Boolean {
            val dir = AppPrefs.meshDir(context)
            val wanted = dir != null && java.io.File(dir).exists() && !AppPrefs.disconnected(context)
            if (wanted) {
                runCatching { context.startForegroundService(Intent(context, NoscatService::class.java)) }
                    .onFailure { ClientHolder.logLine("could not start the background service: $it") }
            }
            return wanted
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NoscatService::class.java))
        }
    }
}
