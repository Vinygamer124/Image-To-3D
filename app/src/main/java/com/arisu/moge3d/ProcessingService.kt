package com.arisu.moge3d

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class ProcessingService : Service() {

    companion object {
        const val ACTION_START = "com.arisu.moge3d.START"
        const val ACTION_CANCEL = "com.arisu.moge3d.CANCEL"
        const val EXTRA_PANO = "pano"
        const val CH_PROGRESS = "progress"
        const val CH_DONE = "done"
        const val NOTI_ID = 1
        const val DONE_ID = 2

        fun inputFile(ctx: Context) = File(ctx.cacheDir, "input_image")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Tiến trình xử lý", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Kết quả", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (job?.isActive == true) job?.cancel() else stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        if (job?.isActive != true) {
            val pano = intent?.getBooleanExtra(EXTRA_PANO, false) == true
            job = scope.launch { process(pano) }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        ServiceCompat.startForeground(
            this, NOTI_ID,
            buildNoti(UiState(Stage.DOWNLOADING, 1, "Đang chuẩn bị…")),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
    }

    private fun set(s: UiState) { AppState.state.value = s }

    private suspend fun process(pano: Boolean) {
        val obs = scope.launch {
            AppState.state.collect { if (it.running) nm.notify(NOTI_ID, buildNoti(it)) }
        }
        try {
            acquireWake()
            val model = ModelManager.file(applicationContext)

            // Bước 1: kiểm tra / tải model
            if (ModelManager.isReady(applicationContext)) {
                set(UiState(Stage.DOWNLOADING, 1, "Model đã có sẵn trên máy", "Bỏ qua bước tải", 1f))
            } else {
                set(UiState(Stage.DOWNLOADING, 1, "Đang tải model MoGe-2 ViT-S từ Hugging Face", "Đang kết nối…", 0f))
                ModelManager.download(applicationContext) { done, total, speed ->
                    val p = (done.toFloat() / total).coerceIn(0f, 1f)
                    set(UiState(Stage.DOWNLOADING, 1, "Đang tải model MoGe-2 ViT-S từ Hugging Face",
                        downloadDetail(done, total, speed), p))
                }
            }

            // Bước 2: nạp model
            set(UiState(Stage.LOADING, 2, "Đang nạp model vào bộ nhớ", "Có thể mất vài giây…"))
            val bmp = ImageUtil.load(inputFile(applicationContext), 2048)
            val engine = try {
                MoGeEngine(model)
            } catch (e: Exception) {
                model.delete()
                throw IllegalStateException("File model lỗi, đã xoá. Hãy thử lại để tải lại.\n${e.message}")
            }

            engine.use {
                // Bước 3: suy luận
                val building = { set(UiState(Stage.BUILDING, 4, "Đang dựng lưới 3D", "Gần xong…")) }
                val mesh = if (pano) {
                    set(UiState(Stage.INFERRING, 3, "Đang suy luận ảnh 360°", "Mặt 1/6", 0f))
                    it.runPano(bmp, { f ->
                        set(UiState(Stage.INFERRING, 3, "Đang suy luận ảnh 360°", "Mặt $f/6 (cắt ảnh thành 6 hướng)", (f - 1) / 6f))
                    }, building)
                } else {
                    set(UiState(Stage.INFERRING, 3, "Đang suy luận hình học 3D", "Chạy trên CPU, vài chục giây tuỳ máy"))
                    it.run(bmp, building)
                }
                AppState.mesh = mesh
                set(UiState(Stage.DONE, 4, "Hoàn tất! Mô hình 3D đã sẵn sàng",
                    (if (mesh.pano) "Kéo: nhìn quanh • Chụm: đổi góc nhìn • 2 ngón: dịch chuyển • Chạm đúp: đặt lại\n"
                            else "Vuốt: xoay • Chụm: thu phóng • 2 ngón: dời • Chạm đúp: đặt lại\n") +
                            "${mesh.vertexCount} đỉnh • ${mesh.triCount} tam giác", 1f))
                postResult(true, "Chạm để xem và xuất mô hình")
            }
        } catch (e: CancellationException) {
            set(UiState(Stage.IDLE, 0, "Đã huỷ", "Bấm Tạo 3D để chạy lại (tiến trình tải được giữ lại)."))
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            set(UiState(Stage.ERROR, 0, "Xử lý thất bại", msg))
            postResult(false, msg.lineSequence().first())
        } finally {
            withContext(NonCancellable) { obs.cancelAndJoin() }
            releaseWake()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun downloadDetail(done: Long, total: Long, speed: Long): String {
        fun mb(b: Long) = String.format(Locale.US, "%.1f", b / 1048576.0)
        val pct = (done * 100 / total).toInt()
        val sb = StringBuilder("${mb(done)} / ${mb(total)} MB ($pct%)")
        if (speed > 0) {
            sb.append(" • ${mb(speed)} MB/s")
            val sec = (total - done) / speed
            sb.append(if (sec >= 60) " • còn ~${sec / 60} phút" else " • còn ~$sec giây")
        }
        return sb.toString()
    }

    private fun openIntent() = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNoti(s: UiState): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ProcessingService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Bước ${s.step}/4 • ${s.title}")
            .setContentText(s.detail.lineSequence().firstOrNull().orEmpty())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openIntent())
            .addAction(0, "Huỷ", cancel)
        if (s.progress >= 0f) b.setProgress(100, (s.progress * 100).toInt(), false)
        else b.setProgress(0, 0, true)
        return b.build()
    }

    private fun postResult(ok: Boolean, text: String) {
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (ok) "Mô hình 3D đã xong" else "Xử lý thất bại")
            .setContentText(text)
            .setContentIntent(openIntent())
            .setAutoCancel(true)
            .build()
        nm.notify(DONE_ID, n)
    }

    private fun acquireWake() {
        val pm = getSystemService(PowerManager::class.java)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "moge3d:work").apply { acquire(30 * 60 * 1000L) }
    }

    private fun releaseWake() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        wake = null
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWake()
        super.onDestroy()
    }
}
