package com.arisu.moge3d

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Xem lưới 3D: 1 ngón xoay, chụm để zoom, 2 ngón dời, chạm đúp đặt lại. */
class MeshView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : GLSurfaceView(ctx, attrs) {

    private val r = MeshRenderer()

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val f = Math.pow(d.scaleFactor.toDouble(), 1.4).toFloat()
            if (r.pano) r.fov = (r.fov / f).coerceIn(15f, 110f)
            else r.dist = (r.dist / f).coerceIn(0.03f, r.defaultDist * 6f)
            requestRender()
            return true
        }
    })

    private val tapDet = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { r.reset(); requestRender(); return true }
    })

    private var lx = 0f
    private var ly = 0f
    private var cnt = 0

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        setRenderer(r)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true
    }

    fun setMesh(m: Mesh?) {
        r.mesh = m
        r.dirty = true
        r.reset()
        requestRender()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        tapDet.onTouchEvent(e)
        val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var sx = 0f; var sy = 0f; var n = 0
        for (i in 0 until e.pointerCount) {
            if (i == skip) continue
            sx += e.getX(i); sy += e.getY(i); n++
        }
        if (n == 0) return true
        val cx = sx / n; val cy = sy / n
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                lx = cx; ly = cy; cnt = n
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = cx - lx; val dy = cy - ly
                lx = cx; ly = cy
                if (cnt == 1) r.rotate(dx, dy) else r.pan(dx, dy, height)
                requestRender()
            }
        }
        return true
    }
}

class MeshRenderer : GLSurfaceView.Renderer {

    @Volatile var mesh: Mesh? = null
    @Volatile var dirty = false
    @Volatile var yaw = 0f
    @Volatile var pitch = 0f
    @Volatile var defaultDist = 3f
    @Volatile var pano = false
    @Volatile var fov = 75f
    private var aspect = 1f
    @Volatile var dist = 3f
    @Volatile var panX = 0f
    @Volatile var panY = 0f

    private var program = 0
    private var uMvp = 0
    private var uMv = 0
    private var uShade = 0
    private var vbo = 0
    private var ebo = 0
    private var count = 0

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val model = FloatArray(16)
    private val tmp = FloatArray(16)
    private val mvp = FloatArray(16)

    fun reset() { yaw = 0f; pitch = 0f; dist = defaultDist; panX = 0f; panY = 0f; fov = 75f }

    fun rotate(dx: Float, dy: Float) {
        val sp = if (pano) 0.4f * fov / 75f else 0.4f
        yaw += dx * sp
        pitch = (pitch + dy * sp).coerceIn(-89f, 89f)
    }

    fun pan(dx: Float, dy: Float, viewH: Int) {
        val k = (if (pano) 2f * Math.tan(Math.toRadians(fov / 2.0)).toFloat() else 0.8284f * dist) / viewH.coerceAtLeast(1)   // 2*tan(22.5°) * dist / chiều cao
        panX += dx * k
        panY -= dy * k
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.07f, 0.08f, 0.12f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        program = link(VERT, FRAG)
        uMvp = GLES30.glGetUniformLocation(program, "uMvp")
        uMv = GLES30.glGetUniformLocation(program, "uMv")
        uShade = GLES30.glGetUniformLocation(program, "uShade")
        vbo = 0; ebo = 0; count = 0
        dirty = true            // context mới -> upload lại
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        GLES30.glViewport(0, 0, w, h)
        aspect = w.toFloat() / h.coerceAtLeast(1)
        // Khoảng cách mặc định: vừa khít model (bán kính ~1) theo cả chiều ngang lẫn dọc
        val old = defaultDist
        defaultDist = (2.8f / minOf(1f, aspect)).coerceIn(2.8f, 6f)
        if (dist == old) dist = defaultDist
    }

    private fun upload() {
        dirty = false
        if (vbo != 0) {
            GLES30.glDeleteBuffers(2, intArrayOf(vbo, ebo), 0)
            vbo = 0; ebo = 0
        }
        val m = mesh
        pano = m?.pano == true
        if (m == null) { count = 0; return }
        val ids = IntArray(2)
        GLES30.glGenBuffers(2, ids, 0)
        vbo = ids[0]; ebo = ids[1]

        val vb = ByteBuffer.allocateDirect(m.vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vb.put(m.vertices).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, m.vertices.size * 4, vb, GLES30.GL_STATIC_DRAW)

        val ib = ByteBuffer.allocateDirect(m.indices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
        ib.put(m.indices).position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ebo)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, m.indices.size * 4, ib, GLES30.GL_STATIC_DRAW)
        count = m.indices.size
    }

    override fun onDrawFrame(gl: GL10?) {
        if (dirty) upload()
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (count == 0) return

        Matrix.perspectiveM(proj, 0, if (pano) fov else 45f, aspect, 0.02f, 300f)
        if (pano) Matrix.setLookAtM(view, 0, 0f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)   // camera ở tâm, nhìn ra ngoài
        else Matrix.setLookAtM(view, 0, 0f, 0f, dist, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, panX, panY, 0f)
        Matrix.rotateM(model, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f)
        Matrix.multiplyMM(tmp, 0, view, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, proj, 0, tmp, 0)

        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES30.glUniformMatrix4fv(uMv, 1, false, tmp, 0)
        GLES30.glUniform1f(uShade, if (pano) 0f else 1f)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, 12)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ebo)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, count, GLES30.GL_UNSIGNED_INT, 0)
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("Shader lỗi: " + GLES30.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        return p
    }

    private companion object {
        const val VERT = """#version 300 es
uniform mat4 uMvp;
uniform mat4 uMv;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aCol;
out vec3 vCol;
out vec3 vPos;
void main() {
    vCol = aCol;
    vPos = (uMv * vec4(aPos, 1.0)).xyz;
    gl_Position = uMvp * vec4(aPos, 1.0);
}"""
        // Đổ bóng nhẹ theo pháp tuyến bề mặt (tính từ đạo hàm vị trí) để thấy rõ khối 3D
        const val FRAG = """#version 300 es
precision highp float;
in vec3 vCol;
in vec3 vPos;
uniform float uShade;
out vec4 o;
void main() {
    vec3 n = normalize(cross(dFdx(vPos), dFdy(vPos)));
    vec3 v = normalize(-vPos);
    float facing = abs(dot(n, v));
    float shade = mix(1.0, 0.62 + 0.38 * smoothstep(0.05, 0.9, facing), uShade);
    vec3 c = vCol * shade;
    c = pow(c, vec3(0.95));
    o = vec4(c, 1.0);
}"""
    }
}
