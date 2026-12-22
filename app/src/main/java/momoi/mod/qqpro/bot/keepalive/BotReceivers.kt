package momoi.mod.qqpro.bot.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.bot.BotEngine
import momoi.mod.qqpro.bot.KernelBridge
import momoi.mod.qqpro.util.Utils

/**
 * Fired by the watchdog alarm (and by the restart alarm a dying service leaves behind).
 *
 * Its whole job is to notice that something is missing and put it back: the service, the engine,
 * the guardian — then re-arm itself. Being an alarm receiver is what makes it survive the process it
 * is supposed to be checking.
 */
class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (!BotConfig.enabled.value) return
        BotKeepAlive.beat(context)

        if (BotConfig.keepForeground.value) BotService.ensureRunning(context)
        if (!BotEngine.isRunning() && KernelBridge.ready()) {
            runCatching { BotEngine.start() }.onFailure { Utils.log("bot: watchdog engine start failed: $it") }
        }
        if (BotConfig.keepGuardian.value) GuardianService.ensureRunning(context)
        if (BotConfig.keepWatchdog.value) BotKeepAlive.armWatchdog(context)
    }
}

/** Lives in the guardian process: revives the guardian when its own alarm fires. */
class GuardianReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (!BotConfig.enabled.value || !BotConfig.keepGuardian.value) return
        GuardianService.ensureRunning(context)
    }
}

/** Boot and app-update recovery: the bot comes back with the device. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action.orEmpty()
        // 由 Shizuku shell 守护发送的拉起广播（显式、非受保护 action，shell 可以发）
        if (action == "momoi.mod.qqpro.bot.REVIVE") {
            if (!BotConfig.enabled.value) return
            Utils.log("bot: revive broadcast")
            BotKeepAlive.start(context)
            if (!BotEngine.isRunning()) {
                runCatching { BotEngine.start() }.onFailure { Utils.log("bot: revive engine start failed: $it") }
            }
            return
        }
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.LOCKED_BOOT_COMPLETED" &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        if (!BotConfig.enabled.value || !BotConfig.keepBoot.value) return
        Utils.log("bot: boot recovery ($action)")
        BotKeepAlive.start(context)
    }
}
