package momoi.mod.qqpro.bot.keepalive

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.util.Utils

/**
 * The second process.
 *
 * Two processes of one package are killed independently, so whichever survives can revive the other.
 * This one is tiny — no QQ code, no UI — and does two things on a timer:
 *
 *  * look for the main process in [ActivityManager.getRunningAppProcesses] and re-launch the bot
 *    service when it is gone;
 *  * check the heartbeat file the main process touches, so a process that is alive but wedged (no
 *    heartbeat for several intervals) is restarted too.
 *
 * It also arms an alarm against itself, because a guardian that dies silently is not a guardian.
 */
class GuardianService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            checkMain()
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Started with startForegroundService, so a foreground notification is mandatory within
        // five seconds — at minimum importance it stays out of the way in the shade.
        runCatching { startForeground(GUARDIAN_NOTIFICATION_ID, buildNotification()) }
        Utils.log("bot: guardian up (pid=${android.os.Process.myPid()})")
    }

    private fun buildNotification(): android.app.Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                GUARDIAN_CHANNEL_ID,
                "机器人守护",
                android.app.NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
        return androidx.core.app.NotificationCompat.Builder(this, GUARDIAN_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("QQ Max 机器人守护")
            .setContentText("守护进程运行中")
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BotConfig.enabled.value || !BotConfig.keepGuardian.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
        armSelfAlarm()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        armSelfAlarm()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun checkMain() {
        if (!BotConfig.enabled.value) return
        val alive = isMainProcessAlive()
        val stale = System.currentTimeMillis() - BotKeepAlive.lastBeat(this) > STALE_MS
        if (!alive || stale) {
            Utils.log("bot: guardian reviving main (alive=$alive stale=$stale)")
            BotService.ensureRunning(this)
        }
    }

    private fun isMainProcessAlive(): Boolean = runCatching {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.runningAppProcesses.any { it.processName == packageName && it.pid != android.os.Process.myPid() }
    }.getOrDefault(true)

    private fun armSelfAlarm() {
        if (!BotConfig.enabled.value || !BotConfig.keepGuardian.value) return
        val intent = Intent(this, GuardianReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getBroadcast(this, 0xB09, intent, flags)
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = System.currentTimeMillis() + SELF_ALARM_MS
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pending)
            }
        }.onFailure { runCatching { am.set(AlarmManager.RTC_WAKEUP, at, pending) } }
    }

    companion object {
        private const val TICK_MS = 45_000L
        private const val SELF_ALARM_MS = 120_000L
        private const val STALE_MS = 15 * 60_000L
        private const val GUARDIAN_CHANNEL_ID = "qqmax_bot_guardian"
        private const val GUARDIAN_NOTIFICATION_ID = 0x4D42

        fun ensureRunning(context: Context) {
            val intent = Intent(context, GuardianService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Utils.log("bot: starting guardian failed: $it") }
        }
    }
}
