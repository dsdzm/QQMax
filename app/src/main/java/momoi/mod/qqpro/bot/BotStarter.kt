package momoi.mod.qqpro.bot

import android.content.Context
import momoi.mod.qqpro.bot.keepalive.BotKeepAlive
import momoi.mod.qqpro.util.Utils

/**
 * The one entry point the process bootstrap calls.
 *
 * A `@Mixin` body is copied into QQ's own package, so it may only touch public members of our
 * classes and must not contain anonymous classes or capturing lambdas. Keeping the real work here —
 * behind one public function — is what lets the hook stay a single line.
 */
object BotStarter {

    /** Called when the QQ process comes up (MsfService.onCreate). */
    fun start(context: Context) {
        if (!BotConfig.enabled.value || !BotConfig.autoStart.value) return
        Thread {
            runCatching {
                BotKeepAlive.start(context.applicationContext)
                BotEngine.start()
            }.onFailure { Utils.log("bot: bootstrap failed: $it") }
        }.apply {
            isDaemon = true
            name = "bot-bootstrap"
        }.start()
    }
}
