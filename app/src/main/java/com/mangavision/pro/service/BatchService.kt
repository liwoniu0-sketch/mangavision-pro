package com.mangavision.pro.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.mangavision.pro.batch.BatchRunner
import com.mangavision.pro.batch.BatchState
import com.mangavision.pro.batch.ImageScanner
import com.mangavision.pro.engine.Eraser
import com.mangavision.pro.engine.MlKitOcrEngine
import com.mangavision.pro.engine.PipelineOrchestrator
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.engine.Typesetter
import com.mangavision.pro.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 批量翻译前台服务。
 *
 * 为什么必须是 Foreground Service：
 * 批量处理几十上百张图可能耗时十几分钟，
 * 普通后台进程会被系统杀掉。前台服务 + 常驻通知是唯一可靠方案。
 *
 * 同时把处理放在 Service 里，用户切到别的 App、锁屏都不中断。
 */
class BatchService : Service() {

    // ⚠️ 关键：用 IO 调度器而非 Default。
    // Default 是为 CPU 密集型设计的，在后台被系统降优先级时会被严重限流；
    // 而我们的任务主要是网络/磁盘等待（翻译 + 读写图），IO 调度器不会因此饿死。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private lateinit var orchestrator: PipelineOrchestrator
    private lateinit var translateEngine: TranslateEngine

    /** 通知刷新观察者，用于 onDestroy 注销 */
    private var notifyListener: ((Unit) -> Unit)? = null

    private val NOTIF_ID = 0x4D56 // 'MV'
    private val CHANNEL_ID = "manga_batch"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        translateEngine = TranslateEngine()
        orchestrator = PipelineOrchestrator(
            context = this,
            ocrEngine = MlKitOcrEngine(this),
            translator = translateEngine,
            eraser = Eraser(),
            typesetter = Typesetter()
        )
        // 状态变化时刷新通知（注册观察者，不覆盖 Activity 的回调）
        // 注意：用局部变量而非可变属性，避免 Kotlin 智能转换失败
        val notifier: (Unit) -> Unit = { updateNotification() }
        notifyListener = notifier
        BatchState.addListener(notifier)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startBatch(intent)
            ACTION_PAUSE -> BatchState.pause()
            ACTION_RESUME -> BatchState.resume()
            ACTION_CANCEL -> {
                BatchState.cancel()
                stopSelfSafely()
            }
        }
        // START_NOT_STICKY：任务态无法在进程重建后恢复，避免误报
        return START_NOT_STICKY
    }

    private fun startBatch(intent: Intent) {
        if (job?.isActive == true) return

        val outUri = intent.getStringExtra(EXTRA_OUT_URI)?.let { android.net.Uri.parse(it) }
        if (outUri == null) {
            BatchState.setPhase(BatchState.Phase.FAILED, "缺少输出文件夹")
            stopSelfSafely()
            return
        }

        val scan = loadPendingScan(intent)
        if (scan == null || scan.items.isEmpty()) {
            BatchState.setPhase(BatchState.Phase.FAILED, "没有待处理图片")
            stopSelfSafely()
            return
        }

        // 启动前台
        startForeground(NOTIF_ID, buildNotification())

        // 每次新任务重置翻译引擎的熔断状态
        runCatching { translateEngine.resetHealth() }

        val runner = BatchRunner(this, orchestrator, buildOptions())

        job = scope.launch {
            try {
                runner.run(scan, outUri)
            } catch (e: Exception) {
                BatchState.setPhase(BatchState.Phase.FAILED, e.message ?: "任务异常")
            } finally {
                updateNotification()
                // 完成后停留几秒再关闭，让用户看到通知结果
                kotlinx.coroutines.delay(2500)
                stopSelfSafely()
            }
        }
    }

    /**
     * Service 无法持久保存大对象，这里通过静态缓存传递扫描结果。
     * PendingScanHolder 由 UI 在启动 Service 前写入。
     */
    private fun loadPendingScan(intent: Intent): ImageScanner.ScanResult? {
        return PendingScanHolder.peek()
    }

    private fun buildOptions(): PipelineOrchestrator.Options {
        val prefs = com.mangavision.pro.util.Prefs(this)
        val provider = prefs.translateProvider
        val adv = prefs.advanced()
        val cfg = TranslateEngine.Config(
            targetIso = "zh-CN",
            llmApiUrl = prefs.llmUrl,
            llmApiKey = prefs.llmKey,
            llmModel = prefs.llmModel,
            useLlm = prefs.llmKey.isNotBlank() && prefs.llmUrl.isNotBlank(),
            provider = provider,
            relayUrl = prefs.relayUrl,
            adv = adv,
            accounts = prefs.accounts(),
            rotation = prefs.rotationPolicy
        )
        return PipelineOrchestrator.Options(
            sourceLang = null,
            translateConfig = cfg,
            style = Typesetter.Style(
                allowVertical = adv.verticalOutput,
                minTextSize = adv.minFontSize,
                maxTextSize = adv.maxFontSize,
                padding = adv.textPadding
            ),
            ocrProvider = prefs.ocrProvider,
            translateProvider = provider,
            ocrSpaceKey = prefs.ocrSpaceKey,
            translateSfx = adv.translateSfx
        )
    }

    // ---------- 通知 ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "批量翻译",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "漫画批量汉化进度"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val percent = BatchState.progressPercent
        val title = when (BatchState.phase) {
            BatchState.Phase.RUNNING -> "正在汉化 $percent%"
            BatchState.Phase.PAUSED -> "已暂停 $percent%"
            BatchState.Phase.DONE -> "已完成"
            BatchState.Phase.CANCELLED -> "已取消"
            BatchState.Phase.FAILED -> "任务失败"
            else -> "批量汉化"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle(title)
            .setContentText(BatchState.message.ifBlank { "准备中…" })
            .setOngoing(BatchState.phase == BatchState.Phase.RUNNING)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (BatchState.phase == BatchState.Phase.RUNNING ||
            BatchState.phase == BatchState.Phase.PAUSED
        ) {
            builder.setProgress(100, percent, false)
        }

        // 进度文案：成功/失败统计
        if (BatchState.totalSuccess + BatchState.totalFailed > 0) {
            builder.setSubText(
                "成功 ${BatchState.totalSuccess} · 失败 ${BatchState.totalFailed}"
            )
        }

        // 操作按钮
        when (BatchState.phase) {
            BatchState.Phase.RUNNING -> builder.addAction(
                0, "暂停", servicePendingIntent(ACTION_PAUSE, 1)
            )
            BatchState.Phase.PAUSED -> builder.addAction(
                0, "继续", servicePendingIntent(ACTION_RESUME, 2)
            )
            else -> {}
        }
        if (BatchState.phase == BatchState.Phase.RUNNING ||
            BatchState.phase == BatchState.Phase.PAUSED
        ) {
            builder.addAction(0, "取消", servicePendingIntent(ACTION_CANCEL, 3))
        }

        return builder.build()
    }

    private fun servicePendingIntent(action: String, code: Int): PendingIntent {
        return PendingIntent.getService(
            this, code,
            Intent(this, BatchService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun stopSelfSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        // 只注销自己注册的那个观察者，不影响 Activity
        notifyListener?.let { BatchState.removeListener(it) }
        notifyListener = null
        job?.cancel()
        scope.cancel()
        try { orchestrator.close() } catch (_: Exception) {}
    }

    companion object {
        const val ACTION_START = "com.mangavision.pro.BATCH_START"
        const val ACTION_PAUSE = "com.mangavision.pro.BATCH_PAUSE"
        const val ACTION_RESUME = "com.mangavision.pro.BATCH_RESUME"
        const val ACTION_CANCEL = "com.mangavision.pro.BATCH_CANCEL"
        const val EXTRA_OUT_URI = "out_uri"

        fun start(context: Context, outUri: android.net.Uri) {
            val i = Intent(context, BatchService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_OUT_URI, outUri.toString())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun sendAction(context: Context, action: String) {
            context.startService(Intent(context, BatchService::class.java).setAction(action))
        }
    }
}

/**
 * 临时持有扫描结果，供 UI → Service 传递。
 * Service 启动后立即取走并清空，避免内存泄漏。
 */
object PendingScanHolder {
    @Volatile private var scan: ImageScanner.ScanResult? = null

    fun put(s: ImageScanner.ScanResult) { scan = s }

    fun peek(): ImageScanner.ScanResult? {
        val s = scan
        scan = null
        return s
    }
}
