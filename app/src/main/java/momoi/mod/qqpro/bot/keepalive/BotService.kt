package momoi.mod.qqpro.bot.keepalive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.bot.BotEngine
import momoi.mod.qqpro.bot.ui.BotSettingsActivity
import momoi.mod.qqpro.util.Utils

/**
 * The foreground service that owns the bot's process priority.
 *
 * It does no work of its own: it exists so the process is not a cache candidate, and it is the thing
 * every other layer re-launches. `START_STICKY` plus a self-scheduled restart in [onDestroy] and
 * [onTaskRemoved] means the usual "swipe it away" and "low memory kill" paths both come back.
 */
class BotService : Service() {

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BotConfig.enabled.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        BotKeepAlive.beat(this)
        runCatching { BotEngine.start() }.onFailure { Utils.log("bot: engine start failed: $it") }
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification())
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // The process is going away while the bot is still wanted: leave a revive behind.
        if (BotConfig.enabled.value) BotKeepAlive.scheduleRestart(this)
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (BotConfig.enabled.value) BotKeepAlive.scheduleRestart(this, 3_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "机器人", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
        val open = Intent(this, BotSettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getActivity(this, 0, open, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("QQ Max 机器人运行中")
            .setContentText(BotEngine.statusText())
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "qqmax_bot"
        private const val NOTIFICATION_ID = 0x4D41

        fun ensureRunning(context: Context) {
            val intent = Intent(context, BotService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Utils.log("bot: starting service failed: $it") }
        }
    }
}
