package com.arisu.moge3d

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.arisu.moge3d.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var hasImage = false
    private var shownMesh: Mesh? = null
    private var exportFormat = "ply"
    private var fullscreen = false

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onImagePicked(uri)
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ensureBattery() }
    private val batteryReq = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { launchProcessing() }
    private val createDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) export(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val f = ProcessingService.inputFile(this)
        if (f.exists()) {
            lifecycleScope.launch {
                try {
                    val bmp = withContext(Dispatchers.IO) { ImageUtil.load(f, 1024) }
                    b.preview.setImageBitmap(bmp)
                    b.swPano.isChecked = bmp.width.toFloat() / bmp.height in 1.9f..2.1f
                    hasImage = true
                    render(AppState.state.value)
                } catch (_: Exception) {}
            }
        }

        b.btnPick.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        b.btnProcess.setOnClickListener {
            if (AppState.state.value.running) {
                startService(Intent(this, ProcessingService::class.java).setAction(ProcessingService.ACTION_CANCEL))
            } else startFlow()
        }
        b.btnPly.setOnClickListener { exportFormat = "ply"; createDoc.launch("model_3d.ply") }
        b.btnObj.setOnClickListener { exportFormat = "obj"; createDoc.launch("model_3d.obj") }
        b.btnFullscreen.setOnClickListener { setFullscreen(!fullscreen) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreen) setFullscreen(false)
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppState.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        b.meshView.onResume()
        NotificationManagerCompat.from(this).cancel(ProcessingService.DONE_ID)
    }

    override fun onPause() {
        b.meshView.onPause()
        super.onPause()
    }

    // ---------- Chọn ảnh ----------
    private fun onImagePicked(uri: Uri) {
        lifecycleScope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) {
                    val dst = ProcessingService.inputFile(this@MainActivity)
                    contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(dst).use { i.copyTo(it) } }
                    ImageUtil.load(dst, 1024)
                }
                hasImage = true
                AppState.mesh = null
                b.preview.setImageBitmap(bmp)
                b.swPano.isChecked = bmp.width.toFloat() / bmp.height in 1.9f..2.1f   // tự nhận diện ảnh 2:1
                AppState.state.value = UiState(Stage.IDLE, 0, "Đã chọn ảnh", "Bấm “Tạo 3D” để bắt đầu.")
            } catch (e: Exception) {
                Snackbar.make(b.root, "Không đọc được ảnh: ${e.message}", Snackbar.LENGTH_LONG).show()
            }
        }
    }

    // ---------- Quyền + tắt tối ưu pin ----------
    private fun startFlow() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        else ensureBattery()
    }

    private fun ensureBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { launchProcessing(); return }
        MaterialAlertDialogBuilder(this)
            .setTitle("Cho phép chạy ngầm")
            .setMessage("Để việc tải model và xử lý không bị hệ thống ngắt khi tắt màn hình, hãy tắt tối ưu pin cho ứng dụng này.")
            .setCancelable(false)
            .setPositiveButton("Mở cài đặt") { _, _ ->
                try {
                    batteryReq.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (e: ActivityNotFoundException) {
                    try { batteryReq.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    catch (e2: ActivityNotFoundException) { launchProcessing() }
                }
            }
            .setNegativeButton("Bỏ qua") { _, _ -> launchProcessing() }
            .show()
    }

    private fun launchProcessing() {
        if (AppState.state.value.running) return
        AppState.mesh = null
        ContextCompat.startForegroundService(
            this, Intent(this, ProcessingService::class.java)
                .setAction(ProcessingService.ACTION_START)
                .putExtra(ProcessingService.EXTRA_PANO, b.swPano.isChecked)
        )
    }

    // ---------- Xuất file ----------
    private fun export(uri: Uri) {
        val mesh = AppState.mesh ?: return
        val fmt = exportFormat
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)!!.use {
                        if (fmt == "ply") Exporter.writePly(mesh, it) else Exporter.writeObj(mesh, it)
                    }
                }
                Snackbar.make(b.root, "Đã lưu mô hình ${fmt.uppercase()}", Snackbar.LENGTH_LONG).show()
            } catch (e: Exception) {
                Snackbar.make(b.root, "Lưu thất bại: ${e.message}", Snackbar.LENGTH_LONG).show()
            }
        }
    }

    // ---------- Toàn màn hình ----------
    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        val vis = if (on) View.GONE else View.VISIBLE
        b.toolbar.visibility = vis
        b.statusCard.visibility = vis
        b.btnRow.visibility = vis
        b.swPano.visibility = vis
        b.exportRow.visibility = if (!on && AppState.state.value.stage == Stage.DONE) View.VISIBLE else View.GONE

        val d = resources.displayMetrics.density
        val m = if (on) 0 else (16 * d).toInt()
        val lp = b.meshCard.layoutParams as LinearLayout.LayoutParams
        lp.setMargins(m, 0, m, 0)
        b.meshCard.layoutParams = lp
        b.meshCard.radius = if (on) 0f else 20 * d
        b.btnFullscreen.setImageResource(if (on) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)

        val c = WindowCompat.getInsetsController(window, b.root)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // ---------- Hiển thị ----------
    private fun render(s: UiState) {
        b.tvStep.text = if (s.step > 0) "Bước ${s.step}/4" else ""
        b.tvStep.visibility = if (s.step > 0) View.VISIBLE else View.GONE
        b.tvStatus.text = when {
            s.title.isNotEmpty() -> s.title
            hasImage -> "Sẵn sàng"
            else -> "Chọn một ảnh để bắt đầu"
        }
        b.tvDetail.text = if (s.detail.isNotEmpty()) s.detail
        else if (hasImage) "Bấm “Tạo 3D” để bắt đầu."
        else "Lần đầu sẽ tải model ~141 MB từ Hugging Face (nên dùng Wi-Fi)."

        when (s.stage) {
            Stage.IDLE, Stage.ERROR -> b.progress.visibility = View.GONE
            else -> {
                b.progress.visibility = View.VISIBLE
                if (s.progress < 0f) {
                    if (!b.progress.isIndeterminate) b.progress.isIndeterminate = true
                } else {
                    if (b.progress.isIndeterminate) b.progress.isIndeterminate = false
                    b.progress.setProgressCompat((s.progress * 100).toInt(), true)
                }
            }
        }

        b.btnProcess.text = if (s.running) "Huỷ" else "Tạo 3D"
        b.btnProcess.isEnabled = s.running || hasImage
        b.btnPick.isEnabled = !s.running
        b.swPano.isEnabled = !s.running
        b.exportRow.visibility = if (s.stage == Stage.DONE && !fullscreen) View.VISIBLE else View.GONE

        val mesh = AppState.mesh
        val showMesh = s.stage == Stage.DONE && mesh != null
        if (!showMesh && fullscreen) setFullscreen(false)
        b.meshView.visibility = if (showMesh) View.VISIBLE else View.GONE
        b.btnFullscreen.visibility = if (showMesh) View.VISIBLE else View.GONE
        b.preview.visibility = if (!showMesh && hasImage) View.VISIBLE else View.GONE
        b.emptyHint.visibility = if (!showMesh && !hasImage) View.VISIBLE else View.GONE
        if (showMesh && shownMesh !== mesh) { b.meshView.setMesh(mesh); shownMesh = mesh }
        if (!showMesh && shownMesh != null) { b.meshView.setMesh(null); shownMesh = null }
    }
}
