package momoi.mod.qqpro.bot.keepalive

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.util.Utils
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit

/**
 * Shizuku 保活层。
 *
 * 普通应用最多只能申请电池优化白名单；通过 Shizuku（用户用 ADB / 无线调试授权后，以 shell
 * 身份执行命令）还能做三件系统级的事：
 *
 *  1. `cmd deviceidle whitelist +com.tencent.qqlite` — 把 QQ 加进 Doze 白名单，息屏不再被
 *     冻结网络和闹钟；
 *  2. `am set-standby-bucket com.tencent.qqlite active` — 把应用放进 active 待机桶，限制后台
 *     运行/网络/Job 的厂商策略会放行；
 *  3. 在 Shizuku 服务进程里拉起一个后台 shell 守护循环（脚本放在 `/data/local/tmp`），发现
 *     QQ 进程不在了就发广播/拉起页面，比应用内的 AlarmManager 更不容易被一同杀掉。
 *
 * 没有授权或 Shizuku 没运行时，所有入口都是安全降级的，不影响其它保活层。
 */
object ShizukuKeepAlive {

    private const val REQUEST_CODE = 0x535A // 'SZ'
    private const val PKG = "com.tencent.qqlite"
    private const val JUMP_ACTIVITY = "com.tencent.qqnt.watch.app.JumpActivity"
    private const val REVIVE_ACTION = "momoi.mod.qqpro.bot.REVIVE"
    private const val GUARD_SCRIPT = "/data/local/tmp/qqmax_keepalive.sh"
    private const val GUARD_PID = "/data/local/tmp/qqmax_keepalive.pid"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    /** 给状态栏/设置页展示的一行缓存状态，避免在 UI 线程做 binder 调用。 */
    @Volatile
    private var stateText: String = "Shizuku 未检测"

    @Volatile
    private var listenersReady = false

    @Volatile
    private var pendingPermissionCallback: ((Boolean) -> Unit)? = null

    private var newProcessMethod: Method? = null
    private val applying = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastAppliedAt: Long = 0L

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQUEST_CODE) return@OnRequestPermissionResultListener
        val ok = grantResult == PackageManager.PERMISSION_GRANTED
        stateText = if (ok) "Shizuku 已授权" else "Shizuku 授权被拒绝"
        val cb = pendingPermissionCallback
        pendingPermissionCallback = null
        if (ok) {
            val ctx = appContext
            if (ctx != null) applyAsync(ctx) else Thread({ applyNow() }, "bot-shizuku").apply { isDaemon = true }.start()
        }
        cb?.invoke(ok)
    }

    // ── 状态 ────────────────────────────────────────────────────────────────────

    fun briefStatus(): String = stateText

    fun isAvailable(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        isAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun registerListenersLocked() {
        if (listenersReady) return
        listenersReady = true
        if (!runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }.isSuccess) {
            listenersReady = false
            return
        }
        runCatching {
            Shizuku.addBinderDeadListener {
                stateText = "Shizuku 服务已断开"
            }
        }
        runCatching {
            Shizuku.addBinderReceivedListener {
                // Shizuku 重启后自动重新应用一次保活
                val ctx = appContext
                if (ctx != null && BotConfig.enabled.value && BotConfig.keepShizuku.value) applyAsync(ctx)
            }
        }
    }

    /** 仅刷新状态文字（可在任意线程调用）。 */
    fun probe() {
        stateText = when {
            !BotConfig.keepShizuku.value -> "Shizuku 保活已关闭"
            !isAvailable() -> "Shizuku 未运行"
            !hasPermission() -> "Shizuku 未授权"
            else -> stateText.takeIf { it.startsWith("Shizuku 已") } ?: stateText
        }
    }

    // ── 授权 ────────────────────────────────────────────────────────────────────

    /**
     * 申请 Shizuku 权限；已授权时直接应用保活并回调 true。回调在主线程。
     * [onResult] 只在有明确结果时回调；弹窗等待期间保持 [pendingPermissionCallback]。
     */
    fun requestPermission(context: Context, onResult: (Boolean) -> Unit) {
        appContext = context.applicationContext
        if (pendingPermissionCallback != null) return
        Thread {
            registerListenersLocked()
            when {
                !BotConfig.keepShizuku.value -> {
                    stateText = "Shizuku 保活已关闭"
                    finishPermission(onResult, false)
                }
                !isAvailable() -> {
                    stateText = "Shizuku 未运行（请先安装并启动 Shizuku）"
                    finishPermission(onResult, false)
                }
                hasPermission() -> {
                    stateText = "Shizuku 已授权"
                    applyNow()
                    finishPermission(onResult, true)
                }
                else -> {
                    pendingPermissionCallback = onResult
                    stateText = "等待 Shizuku 授权弹窗…"
                    try {
                        Shizuku.requestPermission(REQUEST_CODE)
                    } catch (t: Throwable) {
                        pendingPermissionCallback = null
                        stateText = "请求授权失败：${t.message ?: t.javaClass.simpleName}"
                        finishPermission(onResult, false)
                    }
                }
            }
        }.apply { isDaemon = true; name = "bot-shizuku-perm" }.start()
    }

    private fun finishPermission(cb: (Boolean) -> Unit, ok: Boolean) {
        mainHandler.post { cb(ok) }
    }

    // ── 应用保活 ────────────────────────────────────────────────────────────────

    /** 后台线程应用电池白名单 / 待机桶 / 守护脚本。可重复调用。 */
    fun applyAsync(context: Context, force: Boolean = false) {
        appContext = context.applicationContext
        if (!BotConfig.keepShizuku.value) {
            stopAsync()
            return
        }
        if (!force && System.currentTimeMillis() - lastAppliedAt < 10 * 60_000L && stateText.startsWith("Shizuku 已保活")) return
        if (!applying.compareAndSet(false, true)) return
        Thread({
            try {
                applyNow()
            } catch (t: Throwable) {
                stateText = "Shizuku 保活失败：${t.message ?: t.javaClass.simpleName}"
                Utils.log("bot: shizuku apply failed: $t")
            } finally {
                applying.set(false)
            }
        }, "bot-shizuku").apply { isDaemon = true }.start()
    }

    private fun applyNow() {
        if (!isAvailable()) {
            stateText = "Shizuku 未运行"
            return
        }
        if (!hasPermission()) {
            stateText = "Shizuku 未授权"
            return
        }
        registerListenersLocked()

        // 白名单：Doze 下不冻结网络和闹钟
        val whitelistOk = exec("cmd deviceidle whitelist +$PKG").ok
        // 待机桶：设为 active，限制后台的厂商策略会放行
        val bucketOk = exec("am set-standby-bucket $PKG active").ok
        // AppOps 后台运行（老版本 / 部分 ROM 认这个）
        exec("cmd appops set $PKG RUN_IN_BACKGROUND allow")
        exec("cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
        // 直接授予忽略电池优化权限（失败无妨，白名单才是关键）
        exec("pm grant $PKG android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")

        val guardOk = startGuard()

        stateText = buildString {
            append("Shizuku 已保活")
            append(if (whitelistOk) " · 白名单✓" else " · 白名单✗")
            append(if (bucketOk) " 待机桶✓" else " 待机桶✗")
            append(if (guardOk) " 守护✓" else " 守护✗")
        }
        if (whitelistOk || bucketOk || guardOk) lastAppliedAt = System.currentTimeMillis()
        Utils.log("bot: shizuku apply whitelist=$whitelistOk bucket=$bucketOk guard=$guardOk")
    }

    /** 停用 Shizuku 保活：结束 shell 守护循环（白名单/待机桶保留，不影响系统）。 */
    fun stopAsync() {
        lastAppliedAt = 0L
        stateText = if (BotConfig.keepShizuku.value) "Shizuku 保活待机" else "Shizuku 保活已关闭"
        Thread({
            if (isAvailable() && hasPermission()) exec(stopGuardCommand())
        }, "bot-shizuku-stop").apply { isDaemon = true }.start()
    }

    private fun stopGuardCommand(): String =
        "P=$GUARD_PID; if [ -f \"\$P\" ]; then kill \"\$(cat \"\$P\")\" 2>/dev/null; rm -f \"\$P\"; fi; echo stopped"

    // ── shell 守护 ──────────────────────────────────────────────────────────────

    private fun guardScript(): String = """
        #!/system/bin/sh
        PKG=$PKG
        while true; do
          if ! pidof "${'$'}PKG" >/dev/null 2>&1; then
            am broadcast --include-stopped-packages -a $REVIVE_ACTION -n "${'$'}PKG/momoi.mod.qqpro.bot.keepalive.BootReceiver" >/dev/null 2>&1
            sleep 4
            if ! pidof "${'$'}PKG" >/dev/null 2>&1; then
              am start -n "${'$'}PKG/$JUMP_ACTIVITY" >/dev/null 2>&1
            fi
          fi
          sleep 15
        done
    """.trimIndent() + "\n"

    private fun startGuard(): Boolean {
        val b64 = android.util.Base64.encodeToString(guardScript().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val install = exec(
            "echo '$b64' | base64 -d > $GUARD_SCRIPT && chmod 755 $GUARD_SCRIPT"
        )
        if (!install.ok) {
            Utils.log("bot: shizuku guard install failed: ${install.err}")
            return false
        }
        val cmd = """
            P=$GUARD_PID
            if [ -f "${'$'}P" ] && kill -0 "${'$'}(cat "${'$'}P")" 2>/dev/null; then
              echo running
            else
              if command -v nohup >/dev/null 2>&1; then
                nohup sh $GUARD_SCRIPT >/dev/null 2>&1 &
              else
                sh $GUARD_SCRIPT >/dev/null 2>&1 &
              fi
              echo ${'$'}! > "${'$'}P"
              echo started
            fi
        """.trimIndent()
        val r = exec(cmd)
        val started = r.ok && (r.out.contains("running") || r.out.contains("started"))
        if (!started) Utils.log("bot: shizuku guard start failed: code=${r.code} out=${r.out} err=${r.err}")
        return started
    }

    // ── 命令执行 ────────────────────────────────────────────────────────────────

    data class ExecResult(val code: Int, val out: String, val err: String) {
        val ok: Boolean get() = code == 0
    }

    private fun resolveNewProcess(): Method? {
        newProcessMethod?.let { return it }
        val m = runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
        }.getOrNull() ?: return null
        newProcessMethod = m
        return m
    }

    /**
     * 以 shell 身份执行一条命令。依赖 Shizuku 内部私有 `Shizuku.newProcess`（API 13.x 未公开
     * 提供直接执行 shell 的入口，只能反射调用），失败时返回非 0 code。
     */
    fun exec(cmd: String, timeoutSec: Long = 10): ExecResult {
        if (!hasPermission()) return ExecResult(-2, "", "Shizuku 未授权或未运行")
        val method = resolveNewProcess() ?: return ExecResult(-2, "", "找不到 Shizuku.newProcess")
        val proc = try {
            method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? ShizukuRemoteProcess
        } catch (t: Throwable) {
            return ExecResult(-2, "", t.cause?.message ?: t.message ?: t.javaClass.simpleName)
        } ?: return ExecResult(-2, "", "无法创建 shell 进程")

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val outReader = Thread { runCatching { drain(proc.inputStream, outBuf) } }.apply {
            isDaemon = true; name = "bot-shizuku-out"; start()
        }
        val errReader = Thread { runCatching { drain(proc.errorStream, errBuf) } }.apply {
            isDaemon = true; name = "bot-shizuku-err"; start()
        }

        val finished = try {
            proc.waitForTimeout(timeoutSec, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            false
        }
        val code = if (finished) runCatching { proc.exitValue() }.getOrDefault(0) else -1
        if (!finished) runCatching { proc.destroy() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        runCatching { outReader.join(400) }
        runCatching { errReader.join(400) }
        return ExecResult(code, outBuf.toString("UTF-8").trim(), errBuf.toString("UTF-8").trim())
    }

    private fun drain(input: InputStream, out: ByteArrayOutputStream) {
        val buf = ByteArray(1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }
}
