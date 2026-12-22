package momoi.mod.qqpro.bot.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.bot.BotEngine
import momoi.mod.qqpro.util.Utils
import java.io.File

/**
 * Everything that keeps the bot alive, in one place.
 *
 * The layers, from cheapest to most insistent:
 *
 *  1. **Foreground service** ([BotService]) — the only layer the system actually respects. A process
 *     with a foreground service is not a cache candidate, and the notification is what makes the
 *     user aware the bot is running.
 *  2. **Wake lock** — a partial lock while the bot is on, so a dark watch face does not freeze the
 *     socket. Released the moment the bot is switched off.
 *  3. **Watchdog alarm** — an exact alarm every few minutes that re-launches the service if it is
 *     gone. Alarms survive the process; they are the one thing a force-stop does not take with it
 *     on most ROMs (a force-stop cancels them, which is why the guardian exists as well).
 *  4. **Guardian process** ([GuardianService]) — a second, tiny process that watches the main one
 *     and pulls it back up. Two processes in a package are killed independently, so one of them is
 *     usually still there to revive the other.
 *  5. **Boot / update receiver** — the bot comes back after a reboot or an app update.
 *  6. **Network callback** — when the radio returns, sockets are cycled immediately instead of
 *     waiting for the next reconnect timeout.
 *
 * Every layer is individually switchable in the bot settings page, because a watch owner may
 * reasonably want the bot without a permanent wake lock.
 */
object BotKeepAlive {

    const val ACTION_WATCHDOG = "momoi.mod.qqpro.bot.WATCHDOG"
    const val ACTION_RESTART = "momoi.mod.qqpro.bot.RESTART"

    private const val WATCHDOG_REQUEST = 0xB07
    private const val RESTART_REQUEST = 0xB08

    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Bring every enabled layer up. Safe to call repeatedly (the watchdog does). */
    fun start(context: Context) {
        if (!BotConfig.enabled.value) return
        if (BotConfig.keepForeground.value) BotService.ensureRunning(context)
        if (BotConfig.keepWakeLock.value) acquireWakeLock(context)
        if (BotConfig.keepWatchdog.value) armWatchdog(context)
        if (BotConfig.keepGuardian.value) GuardianService.ensureRunning(context)
        if (BotConfig.keepNetworkWatch.value) watchNetwork(context)
        if (BotConfig.keepShizuku.value) ShizukuKeepAlive.applyAsync(context)
        heartbeatFile(context).setLastModified(System.currentTimeMillis())
    }

    fun stop(context: Context) {
        releaseWakeLock()
        unwatchNetwork(context)
        cancelWatchdog(context)
        if (BotConfig.keepShizuku.value) ShizukuKeepAlive.stopAsync()
        runCatching { context.stopService(Intent(context, BotService::class.java)) }
        runCatching { context.stopService(Intent(context, GuardianService::class.java)) }
    }

    /** Called by the settings page after any keep-alive toggle changed. */
    fun refresh(context: Context) {
        if (BotConfig.enabled.value) start(context) else stop(context)
    }

    // ── wake lock ───────────────────────────────────────────────────────────────

    private fun acquireWakeLock(context: Context) {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QQMax:bot").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Utils.log("bot: wake lock failed: $it") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    // ── watchdog ────────────────────────────────────────────────────────────────

    fun armWatchdog(context: Context) {
        val interval = BotConfig.watchdogIntervalMs.value.toLong().coerceAtLeast(60_000L)
        val pending = watchdogIntent(context, ACTION_WATCHDOG)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = System.currentTimeMillis() + interval
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pending)
            }
        }.onFailure {
            // Exact alarms can be refused (no permission / battery saver); an inexact one is still
            // better than nothing because the guardian covers the gap.
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending) }
        }
    }

    /** Ask for a revive in [delayMs] — used by onDestroy / onTaskRemoved. */
    fun scheduleRestart(context: Context, delayMs: Long = 5_000L) {
        if (!BotConfig.enabled.value) return
        val pending = watchdogIntent(context, ACTION_RESTART)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = System.currentTimeMillis() + delayMs
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pending)
            }
        }.onFailure { runCatching { am.set(AlarmManager.RTC_WAKEUP, at, pending) } }
    }

    private fun cancelWatchdog(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        runCatching { am.cancel(watchdogIntent(context, ACTION_WATCHDOG)) }
        runCatching { am.cancel(watchdogIntent(context, ACTION_RESTART)) }
    }

    private fun watchdogIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context, WatchdogReceiver::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(context, if (action == ACTION_WATCHDOG) WATCHDOG_REQUEST else RESTART_REQUEST, intent, flags)
    }

    // ── network ─────────────────────────────────────────────────────────────────

    private fun watchNetwork(context: Context) {
        if (networkCallback != null) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Utils.log("bot: network available, cycling transports")
                    BotEngine.reconnect()
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        heartbeatFile(context).setLastModified(System.currentTimeMillis())
                    }
                }
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        }.onFailure { Utils.log("bot: network watch failed: $it") }
    }

    private fun unwatchNetwork(context: Context) {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .unregisterNetworkCallback(callback)
        }
    }

    // ── cross-process heartbeat ─────────────────────────────────────────────────

    /**
     * The main process touches this file every watchdog tick; the guardian reads its mtime. A file
     * works across processes without the multi-process SharedPreferences dance, and its mtime is a
     * write we get for free.
     */
    fun heartbeatFile(context: Context): File {
        val file = File(context.filesDir, "bot_heartbeat")
        if (!file.exists()) runCatching { file.createNewFile() }
        return file
    }

    fun beat(context: Context) {
        runCatching { heartbeatFile(context).setLastModified(System.currentTimeMillis()) }
    }

    fun lastBeat(context: Context): Long =
        runCatching { heartbeatFile(context).lastModified() }.getOrDefault(0L)
}
