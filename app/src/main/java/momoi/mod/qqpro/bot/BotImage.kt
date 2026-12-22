package momoi.mod.qqpro.bot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import download
import momoi.mod.qqpro.util.Utils
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 看图支持：把 QQ 消息里的图片解析成本地文件，再压成 JPEG data URL 交给 OpenAI 兼容的多模态接口。
 *
 * 内核消息的 PicElement 有时带本地路径（已经看过/下载过），否则只带一个 `gchat.qpic.cn` 的
 * URL；后者在后台线程下载到缓存目录，限制最长边 768px、JPEG 80，避免把大图直接塞进请求体。
 */
object BotImage {

    private const val MAX_EDGE = 768
    private const val MAX_BYTES = 8L * 1024 * 1024

    private fun dir(): File =
        File(Utils.application.cacheDir, "qqmax_bot_img").apply { mkdirs() }

    /** 把一个图片引用（`path:...` / `url:...`）解析成本地文件；取不到返回 null。 */
    fun resolve(ref: String): File? {
        if (ref.isBlank()) return null
        if (ref.startsWith("path:")) {
            val f = File(ref.removePrefix("path:"))
            return f.takeIf { it.isFile && it.length() in 1..MAX_BYTES }
        }
        if (ref.startsWith("url:")) {
            val url = ref.removePrefix("url:")
            val cache = File(dir(), "u_" + Integer.toHexString(url.hashCode()) + ".img")
            if (cache.isFile && cache.length() > 0) return cache
            val latch = CountDownLatch(1)
            var ok = false
            download(url, cache) { success ->
                ok = success
                latch.countDown()
            }
            runCatching { latch.await(12, TimeUnit.SECONDS) }
            return if (ok && cache.isFile && cache.length() in 1..MAX_BYTES) cache else null
        }
        val f = File(ref)
        return f.takeIf { it.isFile && it.length() in 1..MAX_BYTES }
    }

    /** 解析并编码为 `data:image/jpeg;base64,...`。 */
    fun dataUrl(ref: String): String? {
        val f = resolve(ref) ?: return null
        return runCatching { encode(f, MAX_EDGE, 80) }
            .onFailure { Utils.log("bot: image encode failed: $it") }
            .getOrNull()
    }

    /** 把一个本地图片文件编码成 data URL；表情概括用更小的边长/质量省流量。 */
    fun dataUrl(file: File, maxEdge: Int = MAX_EDGE, quality: Int = 80): String? {
        if (!file.isFile || file.length() !in 1..MAX_BYTES) return null
        return runCatching { encode(file, maxEdge, quality) }
            .onFailure { Utils.log("bot: image encode failed: $it") }
            .getOrNull()
    }

    private fun encode(file: File, maxEdge: Int, quality: Int): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge * 2) sample *= 2
        var bmp = BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val longEdge = maxOf(bmp.width, bmp.height)
        if (longEdge > maxEdge) {
            val scale = maxEdge.toFloat() / longEdge
            val w = maxOf(1, (bmp.width * scale).toInt())
            val h = maxOf(1, (bmp.height * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bmp.recycle()
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
