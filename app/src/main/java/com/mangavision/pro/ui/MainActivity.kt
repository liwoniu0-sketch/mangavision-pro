package com.mangavision.pro.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mangavision.pro.BuildConfig
import com.mangavision.pro.batch.BatchState
import com.mangavision.pro.batch.ImageScanner
import com.mangavision.pro.databinding.ActivityMainBinding
import com.mangavision.pro.service.BatchService
import com.mangavision.pro.service.PendingScanHolder
import com.mangavision.pro.update.ApkDownloader
import com.mangavision.pro.update.UpdateChecker
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TaskAdapter
    private lateinit var prefs: Prefs

    private var scanResult: ImageScanner.ScanResult? = null
    private var outputUri: Uri? = null
    private var outputName: String = ""

    /** 多文件夹导入：累积选择的文件夹 Uri（逐个添加） */
    private val selectedFolderUris: MutableList<Uri> = mutableListOf()

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshPending = false

    /** UI 观察者，onResume 注册 / onPause 注销 */
    private var uiListener: ((Unit) -> Unit)? = null

    private var downloadJob: Job? = null
    private var pendingVersion: String = ""

    /** 断点续传：恢复的未完成批次快照 */
    private var pendingSnapshot: com.mangavision.pro.batch.BatchPersist.Snapshot? = null

    /** 重试防重入：单条/批量重试期间为 true，杜绝重复点击重复烧额度 */
    private var retrying: Boolean = false

    // ---------- 选择器 ----------

    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        persistPermission(uri)
        if (!selectedFolderUris.contains(uri)) selectedFolderUris.add(uri)
        doScanFolders(selectedFolderUris)
    }

    private val pickImages = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { persistPermission(it) }
        selectedFolderUris.clear()
        doScanMultiple(uris)
    }

    private val pickOutput = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        persistPermission(uri)
        outputUri = uri
        outputName = resolveDisplayName(uri)
        prefs.lastOutputUri = uri.toString()
        prefs.lastOutputName = outputName
        updateOutputLabel()
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 注册全局崩溃捕获（任何闪退都会留日志）

        com.mangavision.pro.util.CrashHandler.install(this)

        // 关键修复：让系统知道我们要自己处理 insets，避免内容被状态栏覆盖
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        reportLastCrashIfAny()
        applyWindowInsets()

        adapter = TaskAdapter { index -> retrySingle(index) }
        binding.recyclerTasks.layoutManager = LinearLayoutManager(this)
        binding.recyclerTasks.adapter = adapter

        val savedOut = prefs.lastOutputUri
        if (savedOut.isNotBlank()) {
            outputUri = Uri.parse(savedOut)
            outputName = prefs.lastOutputName.ifBlank { "上次的文件夹" }
        }
        updateOutputLabel()
        binding.textVersion.text = "v${BuildConfig.VERSION_NAME}"

        setupListeners()
        refreshUi()
        checkPendingBatch()
        checkUpdateOnLaunch()
    }

    /**
     * 状态栏 inset 修复。
     *
     * 上一版失败原因：把 listener 加在了 CardView 上，
     * CardView 作为 FrameLayout 子类，其 padding 不参与子 View 的布局分发，
     * 导致按钮仍被状态栏覆盖。现在顶栏和底栏都是普通 LinearLayout，padding 会正确生效。
     */
    /**
     * 若上次启动崩过，把堆栈给用户看，方便反馈定位。
     */
    private fun reportLastCrashIfAny() {
        val report = com.mangavision.pro.util.CrashHandler.readLast(this) ?: return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("上次启动异常退出")
            .setMessage(report.take(1600))
            .setPositiveButton("复制原因") { _, _ ->
                try {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", report))
                    showToast("已复制，可发给开发者")
                } catch (_: Exception) {
                }
                com.mangavision.pro.util.CrashHandler.clear(this)
            }
            .setNegativeButton("关闭") { _, _ ->
                com.mangavision.pro.util.CrashHandler.clear(this)
            }
            .show()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.headerBar) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right
            )
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(
                left = nav.left,
                right = nav.right,
                bottom = nav.bottom
            )
            insets
        }
    }

    private fun setupListeners() {
        binding.btnPickFolder.setOnClickListener {
            if (isBusy()) return@setOnClickListener
            pickFolder.launch(null)
        }
        binding.btnClearFolders.setOnClickListener {
            if (isBusy()) return@setOnClickListener
            selectedFolderUris.clear()
            scanResult = null
            BatchState.reset()
            adapter.submit(emptyList())
            refreshUi()
            showToast("已清空所选文件夹")
        }
        binding.btnPickImages.setOnClickListener {
            if (isBusy()) return@setOnClickListener
            pickImages.launch(arrayOf("image/*"))
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnUpdate.setOnClickListener { manualCheckUpdate() }
        binding.btnUpdate.visibility = View.GONE
        binding.outputRow.setOnClickListener {
            if (isBusy()) {
                showToast("任务进行中，暂不能切换导出目录")
                return@setOnClickListener
            }
            pickOutput.launch(null)
        }
        binding.btnStart.setOnClickListener { startBatch() }
        binding.btnRetryAll.setOnClickListener {
            if (pendingSnapshot != null && BatchState.phase == com.mangavision.pro.batch.BatchState.Phase.IDLE) {
                resumeBatch()
            } else {
                retryAllFailed()
            }
        }

        binding.btnPause.setOnClickListener {
            when (BatchState.phase) {
                BatchState.Phase.RUNNING ->
                    BatchService.sendAction(this, BatchService.ACTION_PAUSE)
                BatchState.Phase.PAUSED ->
                    BatchService.sendAction(this, BatchService.ACTION_RESUME)
                else -> {}
            }
        }

        binding.btnCancel.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("取消任务")
                .setMessage("已完成的图片会保留在导出文件夹中，确定停止吗？")
                .setPositiveButton("停止") { _, _ ->
                    BatchService.sendAction(this, BatchService.ACTION_CANCEL)
                }
                .setNegativeButton("继续翻译", null)
                .show()
        }
    }

    // ---------- 更新 ----------

    private fun checkUpdateOnLaunch() {
        lifecycleScope.launch {
            when (val r = UpdateChecker.checkDetailed(BuildConfig.VERSION_NAME)) {
                is UpdateChecker.CheckOutcome.NewVersion -> {
                    binding.btnUpdate.visibility = View.VISIBLE
                    binding.btnUpdate.text = "发现 v${r.info.versionName}"
                    showUpdateDialog(r.info, silent = true)
                }
                else -> { /* 启动时静默：失败/最新都不打扰用户 */ }
            }
        }
    }

    private fun manualCheckUpdate() {
        lifecycleScope.launch {
            binding.btnUpdate.visibility = View.VISIBLE
            binding.btnUpdate.text = "检查中…"
            when (val r = UpdateChecker.checkDetailed(BuildConfig.VERSION_NAME)) {
                is UpdateChecker.CheckOutcome.NewVersion -> {
                    binding.btnUpdate.text = "发现 v${r.info.versionName}"
                    showUpdateDialog(r.info, silent = false)
                }
                is UpdateChecker.CheckOutcome.UpToDate -> {
                    binding.btnUpdate.visibility = View.GONE
                    showToast("已是最新版本 v${BuildConfig.VERSION_NAME}")
                }
                is UpdateChecker.CheckOutcome.Failed -> {
                    binding.btnUpdate.visibility = View.GONE
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("检查更新失败")
                        .setMessage("${r.reason}\n\n不影响使用。可到「设置」页底部「关于与更新」查看手动下载地址，用浏览器下载。")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.ReleaseInfo, silent: Boolean) {
        val sizeText = if (info.sizeBytes > 0)
            "（${"%.1f".format(info.sizeBytes / 1024f / 1024f)} MB）" else ""

        val notes = info.notes
            .replace(Regex("^#+\\s*", RegexOption.MULTILINE), "")
            .trim()
            .take(600)
            .ifBlank { "包含功能优化与问题修复" }

        AlertDialog.Builder(this)
            .setTitle("发现新版本 v${info.versionName} $sizeText")
            .setMessage(notes)
            .setPositiveButton("立即更新") { _, _ -> startDownload(info) }
            .setNeutralButton("手动下载地址") { _, _ -> showManualUrls() }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 手动下载地址（应用内下载不顺时的兜底） */
    private fun showManualUrls() {
        val urls = UpdateChecker.manualDownloadUrls()
        val text = buildString {
            append("复制地址到浏览器打开即可下载最新版：\n\n")
            urls.forEachIndexed { i, u -> append((i + 1).toString() + ". " + u + "\n\n") }
        }
        AlertDialog.Builder(this)
            .setTitle("手动下载地址")
            .setMessage(text)
            .setNeutralButton("复制第一条") { _, _ ->
                try {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("MangaVisionPro 下载地址", urls.first()))
                    showToast("地址已复制")
                } catch (_: Exception) {}
            }
            .setPositiveButton("浏览器打开") { _, _ ->
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(urls.first())))
                } catch (_: Exception) { showToast("没有可用浏览器，请复制地址手动打开") }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 应用内流式下载更新。
     *
     * ⚠️ v4.1.0 关键修复：
     * 旧版用 DownloadManager，在 HyperOS/MIUI 上经常启动失败，
     * 失败后 fallback 到 `Intent.ACTION_VIEW` 打开浏览器 → 用户看到
     * GitHub Releases 页面的**所有历史版本**，点几下就弹出好几个下载框。
     *
     * 现在改为：**纯应用内 OkHttp 流式下载 + 多源自动兜底 + 进度显示**，
     * 任何情况下都绝不再跳浏览器。
     */
    private fun startDownload(info: UpdateChecker.ReleaseInfo) {
        pendingVersion = info.versionName
        val fileName = "MangaVisionPro-${info.versionName}.apk"

        val dialog = AlertDialog.Builder(this)
            .setTitle("正在下载 v${info.versionName}")
            .setMessage("准备中…")
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> downloadJob?.cancel() }
            .create()
        dialog.show()

        downloadJob = lifecycleScope.launch {
            val r = ApkDownloader.download(
                context = this@MainActivity,
                version = info.versionName,
                fileName = fileName,
                onProgress = { done, total, source ->
                    runOnUiThread {
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        dialog.setMessage("$source\n$pct%  ${done / 1024 / 1024}MB / ${total / 1024 / 1024}MB")
                    }
                }
            )
            dialog.dismiss()

            when (r) {
                is ApkDownloader.Result.Success -> {
                    // 校验签名后拉起安装，全程不离开应用
                    if (!ApkDownloader.isLikelyValidApk(r.file)) {
                        showToast("安装包校验失败，请重试")
                        return@launch
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("下载完成")
                        .setMessage("来源：${r.sourceName}\n是否立即安装？")
                        .setPositiveButton("安装") { _, _ ->
                            ApkDownloader.install(this@MainActivity, r.file)
                        }
                        .setNegativeButton("稍后", null)
                        .show()
                }
                is ApkDownloader.Result.Failure -> {
                    // 绝不跳浏览器：只在应用内提示
                    showToast("下载失败：${r.message}")
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("下载失败")
                        .setMessage(
                            "${r.message}\n\n已尝试 ${r.triedSources.size} 个下载源：\n" +
                                r.triedSources.joinToString("\n") { "· $it" }
                        )
                        .setPositiveButton("重试") { _, _ ->
                            startDownload(info)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }
    }

    // ---------- 扫描 ----------

    private fun doScanFolder(uri: Uri) {
        showToast("正在扫描文件夹…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ImageScanner.scanFolder(this@MainActivity, uri)
            }
            applyScanResult(result)
        }
    }

    /** 多文件夹扫描：逐个添加后一次性扫描全部 */
    private fun doScanFolders(uris: List<Uri>) {
        if (uris.isEmpty()) return
        showToast("正在扫描 ${uris.size} 个文件夹…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ImageScanner.scanFolders(this@MainActivity, uris)
            }
            applyScanResult(result)
        }
    }

    private fun doScanMultiple(uris: List<Uri>) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ImageScanner.scanMultiple(this@MainActivity, uris)
            }
            applyScanResult(result)
        }
    }

    private fun applyScanResult(result: ImageScanner.ScanResult) {
        if (result.items.isEmpty()) {
            showToast("没有找到可处理的图片")
            return
        }
        scanResult = result

        // ⚠️ 关键：必须先彻底清空上一批的状态，否则用户看到的是旧结果
        BatchState.reset()

        val statuses = result.items.map {
            BatchState.ItemStatus(name = it.displayName, relativePath = it.relativePath)
        }
        previewItems = statuses
        adapter.submit(statuses)
        binding.layoutEmpty.visibility = View.GONE
        binding.recyclerTasks.visibility = View.VISIBLE
        binding.cardProgress.visibility = View.GONE

        val msg = buildString {
            append("已载入 ${result.items.size} 张图片")
            if (result.multiFolder) append("（来自 ${selectedFolderUris.size} 个文件夹）")
            if (result.truncated) append("（已达数量上限）")
        }
        showToast(msg)

        if (outputUri == null) {
            showToast("请点击顶部选择导出文件夹")
        }
        refreshUi()
    }

    private var previewItems: List<BatchState.ItemStatus> = emptyList()

    /**
     * 启动时检测上次未完成的批次快照。
     * 有则恢复到内存并弹提示；SUCCESS 项已在 loadPending 中自动清理。
     */
    private fun checkPendingBatch() {
        val snap = com.mangavision.pro.batch.BatchPersist.loadPending(this) ?: return
        pendingSnapshot = snap
        com.mangavision.pro.batch.BatchState.restore(snap)
        // 恢复导出目录
        if (snap.outputRootUri.isNotBlank()) {
            outputUri = runCatching { android.net.Uri.parse(snap.outputRootUri) }.getOrNull()
            outputName = snap.outputRootName.ifBlank { "上次的文件夹" }
            updateOutputLabel()
        }
        adapter.submit(com.mangavision.pro.batch.BatchState.items)
        refreshUi()
        AlertDialog.Builder(this)
            .setTitle("发现未完成的汉化任务")
            .setMessage("上次有 " + snap.items.size + " 张未完成（已完成的记录已自动清理，图片保留在文件夹）。\n\n点「继续」接着汉化这些图片。")
            .setPositiveButton("继续") { _, _ -> resumeBatch() }
            .setNegativeButton("稍后") { _, _ -> showToast("点列表下方的「继续未完成」可随时续传") }
            .show()
    }

    /** 断点续传：用恢复的未完成项重建扫描结果并启动后台任务 */
    private fun resumeBatch() {
        val snap = pendingSnapshot ?: run {
            // 若快照对象丢失，重新从磁盘读
            com.mangavision.pro.batch.BatchPersist.loadPending(this).also { pendingSnapshot = it }
        } ?: run { showToast("没有可续传的任务"); return }
        val out = outputUri ?: runCatching { android.net.Uri.parse(snap.outputRootUri) }.getOrNull()
        if (out == null) { showToast("请先重新选择导出文件夹"); pickOutput.launch(null); return }

        // 从快照的未完成项重建 Item（含源图 Uri）
        val restoredItems = com.mangavision.pro.batch.BatchState.items
        if (restoredItems.isEmpty()) { showToast("没有可续传的任务"); return }
        val sourceItems = com.mangavision.pro.batch.BatchState.scanItems
        if (sourceItems.isEmpty()) { showToast("源图片信息丢失，请重新选择"); return }

        val scan = com.mangavision.pro.batch.ImageScanner.ScanResult(
            items = sourceItems,
            rootUri = null,
            rootName = snap.outputRootName,
            isFolder = false,
        )
        previewItems = emptyList()
        com.mangavision.pro.service.PendingScanHolder.put(scan)
        com.mangavision.pro.batch.BatchState.setPhase(com.mangavision.pro.batch.BatchState.Phase.RUNNING, "续传中…")
        com.mangavision.pro.service.BatchService.start(this, out)
        refreshUi()
        showToast("已开始续传 " + sourceItems.size + " 张")
    }

    // ---------- 启动 ----------

    private fun startBatch() {
        val scan = scanResult ?: run {
            showToast("请先选择图片或文件夹")
            return
        }
        val out = outputUri ?: run {
            showToast("请先选择导出文件夹")
            pickOutput.launch(null)
            return
        }
        if (scan.items.isEmpty()) {
            showToast("没有可处理的图片")
            return
        }

        previewItems = emptyList()
        pendingSnapshot = null
        com.mangavision.pro.batch.BatchPersist.clear(this)
        PendingScanHolder.put(scan)
        BatchState.start(scan, out, outputName)
        BatchService.start(this, out)

        refreshUi()
        showToast("已开始后台汉化，可切到后台或锁屏")
    }

    // ---------- UI ----------

    private fun refreshUi() {
        val phase = BatchState.phase
        val hasItems = scanResult != null || BatchState.items.isNotEmpty()
        val running = phase == BatchState.Phase.RUNNING || phase == BatchState.Phase.PAUSED

        if (phase != BatchState.Phase.IDLE && BatchState.items.isNotEmpty()) {
            binding.cardProgress.visibility = View.VISIBLE
            binding.textProgressTitle.text = when (phase) {
                BatchState.Phase.RUNNING -> getString(com.mangavision.pro.R.string.progress_running)
                BatchState.Phase.PAUSED -> getString(com.mangavision.pro.R.string.progress_paused)
                BatchState.Phase.DONE -> getString(com.mangavision.pro.R.string.progress_done)
                BatchState.Phase.CANCELLED -> getString(com.mangavision.pro.R.string.progress_cancelled)
                BatchState.Phase.FAILED -> getString(com.mangavision.pro.R.string.progress_failed)
                else -> getString(com.mangavision.pro.R.string.progress_preparing)
            }
            val pct = BatchState.progressPercent
            binding.textProgressPercent.text = "$pct%"
            binding.progressBar.setProgressCompat(pct, true)

            binding.textStats.text = buildString {
                append("成功 ${BatchState.totalSuccess}")
                append(" · 失败 ${BatchState.totalFailed}")
                if (BatchState.totalSkipped > 0) append(" · 跳过 ${BatchState.totalSkipped}")
                // 醒目显示当前正在处理的文件
                if (phase == BatchState.Phase.RUNNING && BatchState.currentName.isNotBlank()) {
                    append("\n▶ 正在翻译：")
                    append(BatchState.currentName)
                } else if (BatchState.message.isNotBlank()) {
                    append("\n")
                    append(BatchState.message)
                }
            }

            binding.btnPause.visibility = if (running) View.VISIBLE else View.GONE
            binding.btnPause.text = if (phase == BatchState.Phase.PAUSED)
                getString(com.mangavision.pro.R.string.btn_resume)
            else getString(com.mangavision.pro.R.string.btn_pause)
            binding.btnCancel.visibility = if (running) View.VISIBLE else View.GONE

            adapter.submit(BatchState.items)
            binding.recyclerTasks.visibility = View.VISIBLE
            binding.layoutEmpty.visibility = View.GONE
        } else if (previewItems.isNotEmpty()) {
            binding.cardProgress.visibility = View.GONE
            binding.recyclerTasks.visibility = View.VISIBLE
            binding.layoutEmpty.visibility = View.GONE
        } else {
            binding.cardProgress.visibility = View.GONE
            binding.recyclerTasks.visibility = View.GONE
            binding.layoutEmpty.visibility = View.VISIBLE
        }

        binding.btnPickFolder.isEnabled = !running
        binding.btnPickImages.isEnabled = !running
        binding.btnStart.isEnabled = hasItems && outputUri != null && !running
        binding.btnStart.alpha = if (binding.btnStart.isEnabled) 1f else 0.55f

        // 两种场景显示此按钮：① 恢复的未完成批次(续传) ② 任务结束后的可重试失败项
        val isResumeState = pendingSnapshot != null &&
            BatchState.phase == com.mangavision.pro.batch.BatchState.Phase.IDLE
        val failedRetryable = BatchState.items.count {
            it.state == com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED && it.retryable
        }
        val pendingCount = BatchState.items.count {
            it.state != com.mangavision.pro.batch.BatchState.ItemStatus.State.SUCCESS
        }
        binding.btnRetryAll.visibility =
            if (!running && !retrying && (isResumeState || failedRetryable > 0)) View.VISIBLE else View.GONE
        binding.btnRetryAll.isEnabled = !retrying
        binding.btnRetryAll.text = if (isResumeState) {
            "继续未完成 ($pendingCount)"
        } else {
            getString(com.mangavision.pro.R.string.btn_retry_all_failed) + " ($failedRetryable)"
        }
    }

    private fun updateOutputLabel() {
        binding.textOutputDir.text =
            if (outputUri == null) getString(com.mangavision.pro.R.string.output_unset)
            else "「$outputName」"
    }

    private fun isBusy() = BatchState.phase == BatchState.Phase.RUNNING ||
        BatchState.phase == BatchState.Phase.PAUSED

    /**
     * 单条重试：只重跑失败的那一张，不用整批重来。
     */
    private fun retrySingle(index: Int) {
        if (retrying) {
            showToast("已有重试任务进行中，请稍候")
            return
        }
        val item = BatchState.itemAt(index) ?: run {
            showToast("找不到该图片的源信息，请重新导入")
            return
        }
        retrying = true
        refreshUi()
        lifecycleScope.launch {
            try {
                showToast("正在重试：" + item.displayName)
                val runner = com.mangavision.pro.batch.SingleRetryRunner(this@MainActivity)
                val r = runner.retry(index) { stage ->
                    runOnUiThread { binding.textProgressTitle.text = stage }
                }
                adapter.submit(BatchState.items)
                showToast(if (r.success) "重试成功" else "重试失败：" + r.message)
            } finally {
                retrying = false
                refreshUi()
            }
        }
    }

    /**
     * 批量重试全部"可恢复"的失败项。
     * 只重试网络/内存/异常类失败，跳过 IO 类（写入/保存失败，重试大概率仍失败）。
     * 复用 SingleRetryRunner 逐个处理，带防重入与进度提示。
     */
    private fun retryAllFailed() {
        if (retrying) {
            showToast("已有重试任务进行中，请稍候")
            return
        }
        val indices = BatchState.items.mapIndexedNotNull { i, it ->
            if (it.state == com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED && it.retryable) i else null
        }
        if (indices.isEmpty()) {
            showToast("没有可重试的失败项")
            return
        }
        retrying = true
        refreshUi()
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            try {
                val runner = com.mangavision.pro.batch.SingleRetryRunner(this@MainActivity)
                for ((n, idx) in indices.withIndex()) {
                    if (!isActive) break
                    val name = BatchState.itemAt(idx)?.displayName ?: ("第 " + (idx + 1) + " 张")
                    runOnUiThread {
                        binding.textProgressTitle.text = "批量重试 " + (n + 1) + "/" + indices.size + "：" + name
                    }
                    val r = runner.retry(idx)
                    if (r.success) ok++ else fail++
                    adapter.submit(BatchState.items)
                }
                showToast("批量重试完成：成功 " + ok + "，失败 " + fail)
            } finally {
                retrying = false
                refreshUi()
            }
        }
    }

    /** 从 tree uri 推断可读名称 */
    private fun resolveDisplayName(uri: Uri): String {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
            val name = docId.substringAfterLast(':').substringAfterLast('/')
            if (name.isBlank()) "已选文件夹" else name
        } catch (e: Exception) {
            uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { "已选文件夹" }
                ?: "已选文件夹"
        }
    }

    // ---------- 生命周期 ----------

    override fun onResume() {
        super.onResume()
        // ⚠️ v3.1.1：改用 addListener 而非赋值，
        // 否则会覆盖 Service 的观察者，导致通知栏进度冻结
        uiListener = {
            if (!refreshPending) {
                refreshPending = true
                uiHandler.post {
                    refreshPending = false
                    refreshUi()
                }
            }
        }
        uiListener?.let { BatchState.addListener(it) }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        // 只注销自己的观察者，不影响 Service
        uiListener?.let { BatchState.removeListener(it) }
        uiListener = null
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun persistPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
