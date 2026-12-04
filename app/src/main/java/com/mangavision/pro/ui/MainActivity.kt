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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mangavision.pro.batch.BatchState
import com.mangavision.pro.batch.ImageScanner
import com.mangavision.pro.databinding.ActivityMainBinding
import com.mangavision.pro.service.BatchService
import com.mangavision.pro.service.PendingScanHolder
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TaskAdapter
    private lateinit var prefs: Prefs

    private var scanResult: ImageScanner.ScanResult? = null
    private var outputUri: Uri? = null
    private var outputName: String = ""

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshPending = false

    // ---------- 结果回调 ----------

    /** 选择文件夹（递归读取内部图片） */
    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        persistPermission(uri)
        doScanFolder(uri)
    }

    /** 多选图片 */
    private val pickImages = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { persistPermission(it) }
        doScanMultiple(uris)
    }

    /** 选择导出文件夹 */
    private val pickOutput = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        persistPermission(uri)
        outputUri = uri
        outputName = uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
            ?.ifBlank { "已选文件夹" } ?: "已选文件夹"
        prefs.lastOutputUri = uri.toString()
        prefs.lastOutputName = outputName
        updateOutputLabel()
        refreshStartButton()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        adapter = TaskAdapter()
        binding.recyclerTasks.layoutManager = LinearLayoutManager(this)
        binding.recyclerTasks.adapter = adapter

        // 恢复上次的导出目录
        val savedOut = prefs.lastOutputUri
        if (savedOut.isNotBlank()) {
            outputUri = Uri.parse(savedOut)
            outputName = prefs.lastOutputName.ifBlank { "上次的文件夹" }
        }
        updateOutputLabel()

        setupListeners()
        refreshUi()

        // 重新进入时如果任务还在跑，继续显示进度
        if (BatchState.phase == BatchState.Phase.RUNNING ||
            BatchState.phase == BatchState.Phase.PAUSED
        ) {
            scanResult = null
        }
    }

    private fun setupListeners() {
        binding.btnPickFolder.setOnClickListener {
            if (isBusy()) return@setOnClickListener
            pickFolder.launch(null)
        }
        binding.btnPickImages.setOnClickListener {
            if (isBusy()) return@setOnClickListener
            pickImages.launch(arrayOf("image/*"))
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.outputRow.setOnClickListener { pickOutput.launch(null) }

        binding.btnStart.setOnClickListener { startBatch() }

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

        // 把扫描结果同步到状态机，让列表立刻可见
        BatchState.reset()
        val statuses = result.items.map {
            BatchState.ItemStatus(name = it.displayName, relativePath = it.relativePath)
        }
        // 直接用一个轻量方式填充预览列表
        previewItems = statuses
        adapter.submit(statuses)
        binding.layoutEmpty.visibility = View.GONE
        binding.recyclerTasks.visibility = View.VISIBLE

        val extra = buildString {
            append("共 ${result.items.size} 张图片")
            if (result.truncated) append("（已达上限，部分未加载）")
        }
        showToast(extra)

        // 文件夹模式：自动把源文件夹的父级作为输出建议
        if (result.isFolder && outputUri == null) {
            binding.textOutputDir.text = "请选择导出文件夹（需手动指定）"
        }
        refreshUi()
    }

    /** 仅用于扫描后的列表预览，未开始任务时不走服务 */
    private var previewItems: List<BatchState.ItemStatus> = emptyList()

    // ---------- 启动批量 ----------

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

        // 把扫描结果交给 Service
        PendingScanHolder.put(scan)
        BatchState.start(scan, out, outputName)
        BatchService.start(this, out)

        refreshUi()
        showToast("已开始后台批量汉化，可切到后台运行")
    }

    // ---------- UI 刷新 ----------

    private fun refreshUi() {
        val phase = BatchState.phase
        val hasItems = scanResult != null || BatchState.items.isNotEmpty()
        val running = phase == BatchState.Phase.RUNNING || phase == BatchState.Phase.PAUSED

        // 进度卡片
        if (phase != BatchState.Phase.IDLE && BatchState.items.isNotEmpty()) {
            binding.cardProgress.visibility = View.VISIBLE
            binding.textProgressTitle.text = when (phase) {
                BatchState.Phase.RUNNING -> "正在汉化"
                BatchState.Phase.PAUSED -> "已暂停"
                BatchState.Phase.DONE -> "全部完成"
                BatchState.Phase.CANCELLED -> "已取消"
                BatchState.Phase.FAILED -> "任务失败"
                else -> "准备中"
            }
            val pct = BatchState.progressPercent
            binding.textProgressPercent.text = "$pct%"
            binding.progressBar.setProgressCompat(pct, true)

            binding.textStats.text = buildString {
                append("成功 ${BatchState.totalSuccess}")
                append(" · 失败 ${BatchState.totalFailed}")
                if (BatchState.totalSkipped > 0) append(" · 跳过 ${BatchState.totalSkipped}")
                if (BatchState.message.isNotBlank()) {
                    append("\n")
                    append(BatchState.message)
                }
            }

            binding.btnPause.visibility = if (running) View.VISIBLE else View.GONE
            binding.btnPause.text = if (phase == BatchState.Phase.PAUSED) "继续" else "暂停"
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

        // 按钮可用性
        binding.btnPickFolder.isEnabled = !running
        binding.btnPickImages.isEnabled = !running
        binding.btnStart.isEnabled = hasItems && outputUri != null && !running
        binding.btnStart.alpha = if (binding.btnStart.isEnabled) 1f else 0.5f
    }

    private fun refreshStartButton() = refreshUi()

    private fun updateOutputLabel() {
        binding.textOutputDir.text =
            if (outputUri == null) "未选择（点击选择）" else outputName
    }

    private fun isBusy() = BatchState.phase == BatchState.Phase.RUNNING ||
        BatchState.phase == BatchState.Phase.PAUSED

    // ---------- 生命周期 ----------

    override fun onResume() {
        super.onResume()
        // 注册状态监听：后台线程更新 → 主线程合并刷新
        BatchState.listener = {
            if (!refreshPending) {
                refreshPending = true
                uiHandler.post {
                    refreshPending = false
                    refreshUi()
                }
            }
        }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        // 只移除 UI 的监听，Service 自己会设回来
        BatchState.listener = null
    }

    private fun persistPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // 部分来源不支持持久授权，忽略
        }
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
