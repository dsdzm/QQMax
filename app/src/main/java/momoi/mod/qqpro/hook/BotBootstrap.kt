package momoi.mod.qqpro.hook

import com.tencent.mobileqq.msf.service.MsfService
import momoi.anno.mixin.Mixin
import momoi.mod.qqpro.bot.BotStarter

/**
 * Starts the bot when the QQ process comes up.
 *
 * [MsfService] is the right place: it is created once per process, before any UI exists, and it is
 * the service QQ itself keeps alive for push — so the bot gets a process lifetime that matches the
 * connection it depends on. Everything else (listeners, transports, keep-alive layers) is started
 * from [BotStarter], because a mixin body cannot hold that much.
 *
 * [momoi.mod.qqpro.hook.ResidentNotification] hooks the same class with a different method, which
 * is fine — two hook classes may target one class as long as they do not replace the same method.
 */
@Mixin
class BotBootstrap : MsfService() {
    override fun onCreate() {
        super.onCreate()
        BotStarter.start(this)
    }
}
