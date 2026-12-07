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

    fun summary(): String {
        val sb = StringBuilder("Inputs: ")
        session.inputInfo.forEach { (k, v) -> sb.append(k).append(' ').append((v.info as? TensorInfo)?.shape?.toList()).append("; ") }
        sb.append("\nOutputs: ")
        session.outputInfo.forEach { (k, v) -> sb.append(k).append(' ').append((v.info as? TensorInfo)?.shape?.toList()).append("; ") }
        return sb.toString()
    }

    fun run(src: Bitmap, onBuilding: () -> Unit): Mesh {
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

            onBuilding()
            val colorBmp = if (ow == w && oh == h) bmp else Bitmap.createScaledBitmap(src, ow, oh, true)
            val rgb = IntArray(n)
            colorBmp.getPixels(rgb, 0, ow, 0, 0, ow, oh)
            return MeshBuilder.build(pts, valid, rgb, ow, oh)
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
