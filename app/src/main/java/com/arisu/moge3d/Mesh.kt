package com.arisu.moge3d

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.min

/** vertices: x y z r g b (xen kẽ, 6 float/đỉnh). indices: 3 chỉ số/tam giác (CCW nhìn từ phía camera). */
class Mesh(val vertices: FloatArray, val indices: IntArray) {
    val vertexCount get() = vertices.size / 6
    val triCount get() = indices.size / 3
}

object MeshBuilder {

    /** pts: HWC xyz (hệ camera, z hướng tới trước). valid có thể null. rgb: ARGB w*h. */
    fun build(pts: FloatArray, valid: BooleanArray?, rgb: IntArray, w: Int, h: Int): Mesh {
        val n = w * h
        val ok = BooleanArray(n) { i ->
            val x = pts[3 * i]; val y = pts[3 * i + 1]; val z = pts[3 * i + 2]
            x.isFinite() && y.isFinite() && z.isFinite() && z > 1e-6f && (valid == null || valid[i])
        }

        // Loại điểm quá xa (trời, nền vô cực) - nguyên nhân làm model bị co nhỏ / ở rất xa
        run {
            val zz = FloatArray(n)
            var m = 0
            for (i in 0 until n) if (ok[i]) zz[m++] = pts[3 * i + 2]
            if (m > 0) {
                val s = zz.copyOf(m).also { it.sort() }
                val med = s[m / 2]
                val p99 = s[((m - 1) * 0.99f).toInt()]
                val cut = min(p99, med * 4f)
                for (i in 0 until n) if (ok[i] && pts[3 * i + 2] > cut) ok[i] = false
            }
        }

        val idx = IntArray(6 * (w - 1) * (h - 1))
        var ic = 0
        val remap = IntArray(n) { -1 }
        var vc = 0

        fun edgeOk(a: Int, b: Int): Boolean {
            val za = pts[3 * a + 2]; val zb = pts[3 * b + 2]
            return abs(za - zb) <= Config.EDGE_RTOL * min(za, zb)
        }
        fun emit(v: Int) {
            if (remap[v] < 0) remap[v] = vc++
            idx[ic++] = remap[v]
        }
        fun tri(a: Int, b: Int, c: Int) {
            if (edgeOk(a, b) && edgeOk(b, c) && edgeOk(c, a)) { emit(a); emit(b); emit(c) }
        }

        for (i in 0 until h - 1) {
            for (j in 0 until w - 1) {
                val a = i * w + j; val b = a + 1; val c = a + w; val d = c + 1
                if (ok[a] && ok[b] && ok[c]) tri(a, c, b)
                if (ok[b] && ok[c] && ok[d]) tri(b, c, d)
            }
        }
        if (vc == 0) throw IllegalStateException("Không tạo được lưới 3D (không có điểm hợp lệ)")

        // Tâm + tỉ lệ để model nằm gọn trong bán kính ~1
        var cx = 0.0; var cy = 0.0; var cz = 0.0
        for (s in 0 until n) if (remap[s] >= 0) { cx += pts[3 * s]; cy += pts[3 * s + 1]; cz += pts[3 * s + 2] }
        cx /= vc; cy /= vc; cz /= vc
        val dist = FloatArray(vc)
        for (s in 0 until n) if (remap[s] >= 0) {
            val dx = pts[3 * s] - cx; val dy = pts[3 * s + 1] - cy; val dz = pts[3 * s + 2] - cz
            dist[remap[s]] = Math.sqrt(dx * dx + dy * dy + dz * dz).toFloat()
        }
        val sorted = dist.copyOf().also { it.sort() }
        val p98 = sorted[((vc - 1) * 0.95f).toInt()]
        val scale = if (p98 > 1e-6f) 1f / p98 else 1f

        // Lật y, z (OpenCV -> OpenGL) để nhìn từ camera thấy đúng mặt trước
        val verts = FloatArray(vc * 6)
        for (s in 0 until n) {
            val r = remap[s]
            if (r < 0) continue
            val o = r * 6
            verts[o] = (pts[3 * s] - cx.toFloat()) * scale
            verts[o + 1] = -(pts[3 * s + 1] - cy.toFloat()) * scale
            verts[o + 2] = -(pts[3 * s + 2] - cz.toFloat()) * scale
            val p = rgb[s]
            verts[o + 3] = Color.red(p) / 255f
            verts[o + 4] = Color.green(p) / 255f
            verts[o + 5] = Color.blue(p) / 255f
        }
        return Mesh(verts, idx.copyOf(ic))
    }
}
