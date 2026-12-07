package com.arisu.moge3d

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException

object ModelManager {

    fun file(ctx: Context): File {
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        return File(dir, "moge2_vits_normal.onnx")
    }

    fun isReady(ctx: Context): Boolean = file(ctx).let { it.exists() && it.length() >= Config.MODEL_MIN_BYTES }

    /** Tải model (có resume). onProgress(done, total, bytesPerSec). */
    suspend fun download(ctx: Context, onProgress: (Long, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val target = file(ctx)
        val part = File(target.parentFile, target.name + ".part")
        var lastError: Exception? = null

        for (url in Config.MODEL_URLS) {
            for (attempt in 0 until 3) {
                try {
                    fetch(url, part, onProgress)
                    if (part.length() < Config.MODEL_MIN_BYTES) {
                        val n = part.length()
                        part.delete()
                        throw IOException("File tải về quá nhỏ ($n byte)")
                    }
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) throw IOException("Không đổi tên được file model")
                    return@withContext
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    delay(1500L * (attempt + 1))
                }
            }
        }
        throw IOException("Không tải được model: ${lastError?.message}", lastError)
    }

    private suspend fun fetch(url: String, part: File, onProgress: (Long, Long, Long) -> Unit) {
        val existing = if (part.exists()) part.length() else 0L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MoGe3D-Android")
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = conn.responseCode
            if (code == 416) return                       // đã đủ byte, để caller kiểm tra kích thước
            if (code != 200 && code != 206) throw IOException("HTTP $code")

            val append = code == 206 && existing > 0
            val len = conn.contentLengthLong
            val base = if (append) existing else 0L
            val total = if (len > 0) base + len else Config.MODEL_APPROX_BYTES

            var done = base
            var lastT = System.nanoTime()
            var lastDone = done
            var speed = 0L
            val buf = ByteArray(64 * 1024)

            FileOutputStream(part, append).use { out ->
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        currentCoroutineContext().ensureActive()
                        val now = System.nanoTime()
                        if (now - lastT >= 500_000_000L) {
                            val inst = ((done - lastDone) * 1e9 / (now - lastT)).toLong()
                            speed = if (speed == 0L) inst else (speed * 0.6 + inst * 0.4).toLong()
                            onProgress(done, total, speed)
                            lastT = now; lastDone = done
                        }
                    }
                }
            }
            onProgress(done, maxOf(total, done), speed)
        } finally {
            conn.disconnect()
        }
    }
}
