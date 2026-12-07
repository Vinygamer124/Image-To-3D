package com.arisu.moge3d

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MoGeEngine(modelFile: File) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        session = env.createSession(modelFile.absolutePath, opts)
        opts.close()
    }

    private class Out(val name: String, val shape: LongArray, val data: FloatArray)
    private class Raw(val pts: FloatArray, val valid: BooleanArray?, val ow: Int, val oh: Int, val inBmp: Bitmap)
    private class FaceR(val r: FloatArray, val w: Int, val h: Int)

    fun summary(): String {
        val sb = StringBuilder("Inputs: ")
        session.inputInfo.forEach { (k, v) -> sb.append(k).append(' ').append((v.info as? TensorInfo)?.shape?.toList()).append("; ") }
        sb.append("\nOutputs: ")
        session.outputInfo.forEach { (k, v) -> sb.append(k).append(' ').append((v.info as? TensorInfo)?.shape?.toList()).append("; ") }
        return sb.toString()
    }

    // ---------------- Ảnh thường ----------------
    fun run(src: Bitmap, onBuilding: () -> Unit): Mesh {
        val raw = infer(src)
        onBuilding()
        val cb = if (raw.inBmp.width == raw.ow && raw.inBmp.height == raw.oh) raw.inBmp
        else Bitmap.createScaledBitmap(src, raw.ow, raw.oh, true)
        val rgb = IntArray(raw.ow * raw.oh)
        cb.getPixels(rgb, 0, raw.ow, 0, 0, raw.ow, raw.oh)
        return MeshBuilder.build(raw.pts, raw.valid, rgb, raw.ow, raw.oh)
    }

    // ---------------- Ảnh 360° (equirectangular) ----------------
    // Cắt ảnh thành 6 mặt cube (FOV 90°), chạy MoGe-2 cho từng mặt, lấy khoảng cách xuyên tâm
    // theo từng tia rồi ghép lại thành lưới cầu quanh camera.
    fun runPano(src: Bitmap, onFace: (Int) -> Unit, onBuilding: () -> Unit): Mesh {
        val sw = src.width
        val sh = src.height
        val spx = IntArray(sw * sh)
        src.getPixels(spx, 0, sw, 0, 0, sw, sh)

        val inInfo = session.inputInfo[session.inputNames.first()]!!.info as TensorInfo
        val (fs, _) = targetSize(Config.MAX_SIDE, Config.MAX_SIDE, inInfo.shape)
        val s = fs

        val faces = arrayOfNulls<FaceR>(6)
        for (f in 0 until 6) {
            onFace(f + 1)
            val fx = Pano.F[f]; val rx = Pano.R[f]; val ux = Pano.U[f]
            val px = IntArray(s * s)
            for (i in 0 until s) {
                val b = 1f - 2f * (i + 0.5f) / s
                for (j in 0 until s) {
                    val a = 2f * (j + 0.5f) / s - 1f
                    px[i * s + j] = Pano.sample(
                        spx, sw, sh,
                        fx[0] + a * rx[0] + b * ux[0],
                        fx[1] + a * rx[1] + b * ux[1],
                        fx[2] + a * rx[2] + b * ux[2]
                    )
                }
            }
            val fb = Bitmap.createBitmap(px, s, s, Bitmap.Config.ARGB_8888)
            val raw = infer(fb)
            val n = raw.ow * raw.oh
            val r = FloatArray(n)
            for (k in 0 until n) {
                val x = raw.pts[3 * k]; val y = raw.pts[3 * k + 1]; val z = raw.pts[3 * k + 2]
                val ok = x.isFinite() && y.isFinite() && z.isFinite() && z > 1e-6f && (raw.valid == null || raw.valid[k])
                r[k] = if (ok) sqrt(x * x + y * y + z * z) else Float.NaN
            }
            faces[f] = FaceR(r, raw.ow, raw.oh)
        }

        onBuilding()
        val ow = Config.PANO_W
        val oh = ow / 2
        val rGrid = FloatArray(ow * oh)
        for (i in 0 until oh) {
            val lat = (0.5f - (i + 0.5f) / oh) * Math.PI.toFloat()
            val cl = Math.cos(lat.toDouble()).toFloat(); val sl = Math.sin(lat.toDouble()).toFloat()
            for (j in 0 until ow) {
                val lon = ((j + 0.5f) / ow - 0.5f) * 2f * Math.PI.toFloat()
                val dx = cl * Math.sin(lon.toDouble()).toFloat()
                val dy = sl
                val dz = -cl * Math.cos(lon.toDouble()).toFloat()
                val face = Pano.faceOf(dx, dy, dz)
                val fr = faces[face]!!
                val den = dx * Pano.F[face][0] + dy * Pano.F[face][1] + dz * Pano.F[face][2]
                val a = (dx * Pano.R[face][0] + dy * Pano.R[face][1] + dz * Pano.R[face][2]) / den
                val b = (dx * Pano.U[face][0] + dy * Pano.U[face][1] + dz * Pano.U[face][2]) / den
                val jj = (((a + 1f) / 2f) * fr.w).toInt().coerceIn(0, fr.w - 1)
                val ii = (((1f - b) / 2f) * fr.h).toInt().coerceIn(0, fr.h - 1)
                rGrid[i * ow + j] = fr.r[ii * fr.w + jj]
            }
        }
        val cb = Bitmap.createScaledBitmap(src, ow, oh, true)
        val rgb = IntArray(ow * oh)
        cb.getPixels(rgb, 0, ow, 0, 0, ow, oh)
        return MeshBuilder.buildPano(rGrid, rgb, ow, oh)
    }

    // ---------------- Suy luận 1 ảnh ----------------
    private fun infer(src: Bitmap): Raw {
        val inName = session.inputNames.first()
        val inInfo = session.inputInfo[inName]!!.info as TensorInfo
        val (w, h) = targetSize(src.width, src.height, inInfo.shape)

        val bmp = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // NCHW float32, [0,1]
        val fb = ByteBuffer.allocateDirect(4 * 3 * w * h).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val plane = w * h
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (c in 0 until 3) {
            val shift = 16 - 8 * c
            for (i in 0 until plane) {
                var v = ((px[i] shr shift) and 0xFF) / 255f
                if (Config.NORMALIZE_IMAGENET) v = (v - mean[c]) / std[c]
                fb.put(c * plane + i, v)
            }
        }
        fb.rewind()

        val tensors = ArrayList<OnnxTensor>()
        val inputs = HashMap<String, OnnxTensor>()
        val main = OnnxTensor.createTensor(env, fb, longArrayOf(1, 3, h.toLong(), w.toLong()))
        tensors.add(main); inputs[inName] = main

        // Nếu model có thêm input phụ (vd. num_tokens) thì đưa số token vào
        val numTokens = (w / Config.PATCH) * (h / Config.PATCH)
        for (name in session.inputNames.drop(1)) {
            val info = session.inputInfo[name]!!.info as TensorInfo
            val shape = if (info.shape.isEmpty()) longArrayOf() else longArrayOf(1)
            val t = when (info.type) {
                OnnxJavaType.INT64 -> OnnxTensor.createTensor(env,
                    ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer().apply { put(numTokens.toLong()); rewind() }, shape)
                OnnxJavaType.INT32 -> OnnxTensor.createTensor(env,
                    ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(numTokens); rewind() }, shape)
                else -> OnnxTensor.createTensor(env,
                    ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(numTokens.toFloat()); rewind() }, shape)
            }
            tensors.add(t); inputs[name] = t
        }

        val result = session.run(inputs)
        try {
            val outs = ArrayList<Out>()
            for (e in result) {
                val t = e.value as? OnnxTensor ?: continue
                val info = t.info
                when (info.type) {
                    OnnxJavaType.FLOAT -> {
                        val f = t.floatBuffer
                        val arr = FloatArray(f.remaining()); f.get(arr)
                        outs.add(Out(e.key, info.shape, arr))
                    }
                    OnnxJavaType.BOOL -> {
                        val bb = t.byteBuffer
                        val arr = FloatArray(bb.remaining()) { if (bb.get() != 0.toByte()) 1f else 0f }
                        outs.add(Out(e.key, info.shape, arr))
                    }
                    else -> {}
                }
            }

            fun is3ch(o: Out) = o.shape.size == 4 && (o.shape[1] == 3L || o.shape[3] == 3L)
            val points = outs.firstOrNull { it.name.contains("point", true) && is3ch(it) }
                ?: outs.firstOrNull { is3ch(it) && !it.name.contains("normal", true) }
                ?: throw IllegalStateException("Không tìm thấy output point map.\n" + summary())
            val maskOut = outs.firstOrNull { it.name.contains("mask", true) }

            val nchw = points.shape[1] == 3L && points.shape[3] != 3L
            val oh = (if (nchw) points.shape[2] else points.shape[1]).toInt()
            val ow = (if (nchw) points.shape[3] else points.shape[2]).toInt()
            val n = ow * oh
            if (points.data.size != n * 3) throw IllegalStateException("Kích thước output lạ.\n" + summary())

            val pts: FloatArray = if (!nchw) points.data else FloatArray(n * 3).also { d ->
                for (i in 0 until n) for (c in 0 until 3) d[3 * i + c] = points.data[c * n + i]
            }

            var valid: BooleanArray? = null
            if (maskOut != null && maskOut.data.size == n) {
                val logits = (maskOut.data.minOrNull() ?: 0f) < 0f
                val th = if (logits) 0f else 0.5f
                valid = BooleanArray(n) { maskOut.data[it] > th }
            }
            return Raw(pts, valid, ow, oh, bmp)
        } finally {
            result.close()
            tensors.forEach { it.close() }
        }
    }

    private fun targetSize(sw: Int, sh: Int, shape: LongArray): Pair<Int, Int> {
        val fh = shape.getOrNull(2)?.takeIf { it > 0 }?.toInt()
        val fw = shape.getOrNull(3)?.takeIf { it > 0 }?.toInt()
        if (fh != null && fw != null) return fw to fh
        val s = Config.MAX_SIDE.toFloat() / max(sw, sh)
        fun snap(v: Float) = max(8, (v / Config.PATCH).roundToInt()) * Config.PATCH
        return snap(sw * s) to snap(sh * s)
    }

    override fun close() {
        session.close()
    }
}

/** Hình học equirectangular <-> 6 mặt cube. Hệ toạ độ: x phải, y lên, tâm ảnh nhìn về -z. */
object Pano {
    // 0 trước, 1 phải, 2 sau, 3 trái, 4 trên, 5 dưới.  R = F × U
    val F = arrayOf(floatArrayOf(0f, 0f, -1f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 1f),
        floatArrayOf(-1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, -1f, 0f))
    val U = arrayOf(floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 1f, 0f),
        floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, 0f, -1f))
    val R = arrayOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(-1f, 0f, 0f),
        floatArrayOf(0f, 0f, -1f), floatArrayOf(1f, 0f, 0f), floatArrayOf(1f, 0f, 0f))

    fun faceOf(x: Float, y: Float, z: Float): Int {
        val ax = Math.abs(x); val ay = Math.abs(y); val az = Math.abs(z)
        return when {
            ay >= ax && ay >= az -> if (y > 0) 4 else 5
            ax >= az -> if (x > 0) 1 else 3
            else -> if (z < 0) 0 else 2
        }
    }

    /** Lấy mẫu song tuyến tính từ ảnh equirectangular theo hướng (x,y,z). */
    fun sample(px: IntArray, w: Int, h: Int, x: Float, y: Float, z: Float): Int {
        val len = sqrt(x * x + y * y + z * z)
        val lon = Math.atan2(x.toDouble(), -z.toDouble()).toFloat()
        val lat = Math.asin((y / len).toDouble().coerceIn(-1.0, 1.0)).toFloat()
        val fx = (lon / (2f * Math.PI.toFloat()) + 0.5f) * w - 0.5f
        val fy = (0.5f - lat / Math.PI.toFloat()) * h - 0.5f
        val x0 = Math.floor(fx.toDouble()).toInt()
        val y0 = Math.floor(fy.toDouble()).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val xa = Math.floorMod(x0, w); val xb = Math.floorMod(x0 + 1, w)
        val ya = y0.coerceIn(0, h - 1); val yb = (y0 + 1).coerceIn(0, h - 1)
        val p00 = px[ya * w + xa]; val p10 = px[ya * w + xb]
        val p01 = px[yb * w + xa]; val p11 = px[yb * w + xb]
        var out = 0xFF shl 24
        for (sh in intArrayOf(16, 8, 0)) {
            val c00 = (p00 shr sh) and 0xFF; val c10 = (p10 shr sh) and 0xFF
            val c01 = (p01 shr sh) and 0xFF; val c11 = (p11 shr sh) and 0xFF
            val top = c00 + (c10 - c00) * tx
            val bot = c01 + (c11 - c01) * tx
            val v = (top + (bot - top) * ty).roundToInt().coerceIn(0, 255)
            out = out or (v shl sh)
        }
        return out
    }
}
