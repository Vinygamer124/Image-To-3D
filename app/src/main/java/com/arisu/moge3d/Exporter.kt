package com.arisu.moge3d

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Exporter {

    /** PLY nhị phân, có màu đỉnh. Mở được bằng MeshLab / Blender / CloudCompare. */
    fun writePly(m: Mesh, out: OutputStream) {
        val bo = BufferedOutputStream(out, 1 shl 16)
        val header = "ply\nformat binary_little_endian 1.0\ncomment MoGe3D\n" +
                "element vertex ${m.vertexCount}\n" +
                "property float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\n" +
                "element face ${m.triCount}\nproperty list uchar int vertex_indices\nend_header\n"
        bo.write(header.toByteArray(Charsets.US_ASCII))

        val vb = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
        val v = m.vertices
        for (i in 0 until m.vertexCount) {
            vb.clear()
            val o = i * 6
            vb.putFloat(v[o]).putFloat(v[o + 1]).putFloat(v[o + 2])
            vb.put((v[o + 3] * 255f + 0.5f).toInt().toByte())
            vb.put((v[o + 4] * 255f + 0.5f).toInt().toByte())
            vb.put((v[o + 5] * 255f + 0.5f).toInt().toByte())
            bo.write(vb.array(), 0, 15)
        }
        val fb = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        val ix = m.indices
        for (t in 0 until m.triCount) {
            fb.clear()
            fb.put(3).putInt(ix[3 * t]).putInt(ix[3 * t + 1]).putInt(ix[3 * t + 2])
            bo.write(fb.array(), 0, 13)
        }
        bo.flush()
    }

    /** OBJ (v x y z r g b — MeshLab/Blender đọc được màu đỉnh). */
    fun writeObj(m: Mesh, out: OutputStream) {
        val w = BufferedOutputStream(out, 1 shl 16).bufferedWriter(Charsets.US_ASCII)
        w.write("# MoGe3D\n")
        val v = m.vertices
        val sb = StringBuilder()
        for (i in 0 until m.vertexCount) {
            val o = i * 6
            sb.setLength(0)
            sb.append("v ").append(v[o]).append(' ').append(v[o + 1]).append(' ').append(v[o + 2])
                .append(' ').append(v[o + 3]).append(' ').append(v[o + 4]).append(' ').append(v[o + 5]).append('\n')
            w.write(sb.toString())
        }
        val ix = m.indices
        for (t in 0 until m.triCount) {
            sb.setLength(0)
            sb.append("f ").append(ix[3 * t] + 1).append(' ').append(ix[3 * t + 1] + 1).append(' ').append(ix[3 * t + 2] + 1).append('\n')
            w.write(sb.toString())
        }
        w.flush()
    }
}
