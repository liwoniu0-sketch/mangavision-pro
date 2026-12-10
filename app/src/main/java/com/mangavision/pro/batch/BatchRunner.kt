package com.mangavision.pro.batch

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.mangavision.pro.engine.PipelineOrchestrator
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.engine.Typesetter
import com.mangavision.pro.util.BitmapLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 批量任务状态。
 *
 * 全局单例，Activity 与 Service 共享同一份状态，
 * 保证「用户切后台 / 屏幕旋转 / 重进应用」时进度不丢。
 */
object BatchState {

    enum class Phase { IDLE, SCANNING, RUNNING, PAUSED, DONE, CANCELLED, FAILED }

    /** 失败原因分类，供"批量重试"判断是否值得重试 */
    enum class FailKind { NETWORK, OCR, MEMORY, IO, OTHER }

    data class ItemStatus(
        val name: String,
        val relativePath: String,
        val state: State = State.PENDING,
        val message: String = "",
        val failKind: FailKind = FailKind.OTHER
    ) {
        enum class State { PENDING, RUNNING, SUCCESS, FAILED, SKIPPED }
        /** IO 类失败（写入/保存）重试大概率仍失败，不纳入批量重试 */
        val retryable: Boolean get() = failKind != FailKind.IO
    }

    @Volatile var phase: Phase = Phase.IDLE
        private set

    @Volatile var items: List<ItemStatus> = emptyList()
        private set

    @Volatile var currentIndex: Int = 0
        private set

    @Volatile var message: String = ""
        private set

    @Volatile var outputRootUri: Uri? = null
        private set

    @Volatile var outputRootName: String = ""
        private set

    /**
     * 本批次的输出子目录名。
     * 选文件夹时 = "yyyyMMdd_HHmmss_原文件夹名"，所有图片平铺进这同一个子目录；
     * 多选图片时为空 = 直接平铺在导出根目录。
     */
    @Volatile var batchSubDir: String = ""
        private set

    /** 是否多文件夹批次（导出时按 relativePath 建源文件夹子目录） */
    @Volatile var multiFolderBatch: Boolean = false
        private set

    @Volatile var totalSuccess: Int = 0
        private set

    @Volatile var totalFailed: Int = 0
        private set

    @Volatile var totalSkipped: Int = 0
        private set

    /** 批次唯一标识：每次 start() 刷新，UI 据此判断是不是新一批任务 */
    @Volatile var batchId: Long = 0L
        private set

    /** 当前正在处理的文件名，UI 顶部直接显示 */
    @Volatile var currentName: String = ""
        private set

    /**
     * 原始扫描项（含 Uri），保留用于**单条重试**。
     * 失败的任务项可以凭 index 直接取回源图重新处理。
     */
    @Volatile var scanItems: List<ImageScanner.Item> = emptyList()
        private set

    /** 取第 index 项的源信息（供单条重试） */
    fun itemAt(index: Int): ImageScanner.Item? = scanItems.getOrNull(index)

    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    /**
     * 进度观察者集合。
     *
     * ⚠️ v3.1.1 关键修复：
     * 旧版是**单槽变量** `var listener: ((Unit)->Unit)?`，
     * Service 和 Activity 会互相覆盖 —— 谁后写谁生效，另一方收不到通知。
     *
     * 表现：停在 App 界面时进度**完全冻结**（Activity 的 listener 被 Service 覆盖），
     * 切到桌面再切回来（onPause 置 null → onResume 重设）才恢复刷新。
     *
     * 现在改为**多观察者列表**，Service 和 Activity 可以同时收到通知。
     */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Unit) -> Unit>()

    /** 注册观察者（返回取消注册的句柄） */
    fun addListener(l: (Unit) -> Unit) {
        listeners.add(l)
    }

    /** 移除观察者 */
    fun removeListener(l: (Unit) -> Unit) {
        listeners.remove(l)
    }

    /** 兼容旧写法：设置=清空后添加单个；置 null=清空全部 */
    @Deprecated("请使用 addListener / removeListener")
    var listener: ((Unit) -> Unit)?
        get() = listeners.firstOrNull()
        set(value) {
            listeners.clear()
            if (value != null) listeners.add(value)
        }

    // ---------- 生命周期控制 ----------

    /**
     * 开始新任务。
     *
     * ⚠️ 必须先彻底重置所有状态，否则上一轮的"成功 N"会残留，
     * 用户导入新图片时看到的还是旧结果（v2.5.0 修复）。
     */
    fun start(scan: ImageScanner.ScanResult, outRootUri: Uri, outRootName: String) {
        // 先整体清空，杜绝旧数据残留
        resetQuietly()

        paused.set(false)
        cancelled.set(false)
        items = scan.items.map {
            ItemStatus(name = it.displayName, relativePath = it.relativePath)
        }
        // 保留源信息，供失败后的单条重试
        scanItems = scan.items
        currentIndex = 0
        totalSuccess = 0
        totalFailed = 0
        totalSkipped = 0
        outputRootUri = outRootUri
        outputRootName = outRootName
        // 多文件夹：batchSubDir 只放时间戳，relativePath 已含源文件夹名前缀，
        // createOutputFile 按 relativePath 建"源文件夹/"子目录 → 每个导入文件夹对应一个导出子目录。
        // 单文件夹：建"时间_文件夹名"单一子目录；多选图片：空，平铺根目录。
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        batchSubDir = when {
            scan.multiFolder -> ts
            scan.isFolder -> {
                val safe = scan.rootName.replace(Regex("[/\\\\:*?\"<>|]"), "_").take(50).ifBlank { "漫画" }
                ts + "_" + safe
            }
            else -> ""
        }
        multiFolderBatch = scan.multiFolder
        batchId = System.currentTimeMillis()  // 用于 UI 判断是不是新一批
        phase = Phase.RUNNING
        message = "准备中…"
        notifyChanged()
    }

    /** 只清状态不触发回调，供 start() 内部使用 */
    private fun resetQuietly() {
        paused.set(false)
        cancelled.set(false)
        items = emptyList()
        currentIndex = 0
        totalSuccess = 0
        totalFailed = 0
        totalSkipped = 0
        message = ""
        batchSubDir = ""
        multiFolderBatch = false
        phase = Phase.IDLE
    }

    fun pause() {
        if (phase == Phase.RUNNING) {
            paused.set(true)
            phase = Phase.PAUSED
            message = "已暂停"
            notifyChanged()
        }
    }

    fun resume() {
        if (phase == Phase.PAUSED) {
            paused.set(false)
            phase = Phase.RUNNING
            notifyChanged()
        }
    }

    fun cancel() {
        cancelled.set(true)
        paused.set(false)
        if (phase == Phase.RUNNING || phase == Phase.PAUSED) {
            phase = Phase.CANCELLED
            message = "已取消"
            notifyChanged()
        }
    }

    fun reset() {
        paused.set(false)
        cancelled.set(false)
        phase = Phase.IDLE
        items = emptyList()
        currentIndex = 0
        totalSuccess = 0
        totalFailed = 0
        totalSkipped = 0
        message = ""
        currentName = ""
        batchId = 0L
        notifyChanged()
    }

    /**
     * 从持久化快照恢复未完成任务（断点续传）。
     * 恢复后处于 IDLE 态，等用户点「继续」才真正开跑。
     */
    fun restore(snap: BatchPersist.Snapshot) {
        resetQuietly()
        // items 与 scanItems 必须严格一一对应（索引对齐），否则续传会错乱。
        // 用同一份过滤后的 pair：只保留源图 Uri 可解析的项。
        val aligned = snap.items.mapNotNull { saved ->
            val u = runCatching { Uri.parse(saved.uriString) }.getOrNull() ?: return@mapNotNull null
            // 恢复时 RUNNING 视为 PENDING（上次可能被强杀，没跑完）
            val st = if (saved.state == ItemStatus.State.RUNNING) ItemStatus.State.PENDING else saved.state
            val status = ItemStatus(name = saved.displayName, relativePath = saved.relativePath,
                state = st, message = saved.message, failKind = saved.failKind)
            status to ImageScanner.Item(u, saved.displayName, saved.relativePath)
        }
        items = aligned.map { it.first }
        scanItems = aligned.map { it.second }
        outputRootUri = runCatching { Uri.parse(snap.outputRootUri) }.getOrNull()
        outputRootName = snap.outputRootName
        batchSubDir = snap.batchSubDir
        multiFolderBatch = snap.multiFolder
        batchId = snap.batchId
        phase = Phase.IDLE
        message = "已恢复 ${items.size} 张未完成任务"
        notifyChanged()
    }

    fun isPaused(): Boolean = paused.get()
    fun isCancelled(): Boolean = cancelled.get()

    internal fun updateItem(index: Int, transform: (ItemStatus) -> ItemStatus) {
        if (index !in items.indices) return
        val list = items.toMutableList()
        list[index] = transform(list[index])
        items = list
        notifyChanged()
    }

    internal fun setMessage(msg: String) {
        message = msg
        notifyChanged()
    }

    internal fun setIndex(i: Int) {
        currentIndex = i
        notifyChanged()
    }

    internal fun setCurrentName(name: String) {
        currentName = name
        notifyChanged()
    }

    internal fun setPhase(p: Phase, msg: String = "") {
        phase = p
        if (msg.isNotEmpty()) message = msg
        notifyChanged()
    }

    internal fun incSuccess() { totalSuccess++; notifyChanged() }
    internal fun incFailed() { totalFailed++; notifyChanged() }
    /** 自动重试成功：失败数-1、成功数+1 */
    internal fun markRecovered() {
        if (totalFailed > 0) totalFailed--
        totalSuccess++
        notifyChanged()
    }
    internal fun incSkipped() { totalSkipped++; notifyChanged() }

    private fun notifyChanged() {
        // 通知所有观察者，单个异常不影响其他
        for (l in listeners) {
            try { l(Unit) } catch (_: Exception) {}
        }
    }

    val progressPercent: Int
        get() {
            val total = items.size
            if (total == 0) return 0
            return ((currentIndex.toFloat() / total) * 100).toInt().coerceIn(0, 100)
        }
}

/**
 * 批量执行器。
 *
 * 逐张处理并实时写盘，**每张完成立即保存**，
 * 这样即使中途取消，已完成的图片也已经在目标文件夹里。
 */
class BatchRunner(
    private val context: Context,
    private val orchestrator: PipelineOrchestrator,
    private val options: PipelineOrchestrator.Options
) {

    suspend fun run(scan: ImageScanner.ScanResult, outRootUri: Uri) = withContext(Dispatchers.IO) {
        val outRoot = DocumentFile.fromTreeUri(context, outRootUri)
        if (outRoot == null) {
            BatchState.setPhase(BatchState.Phase.FAILED, "无法访问输出文件夹")
            return@withContext
        }

        val total = scan.items.size
        // 输出清晰度：整批只读一次配置
        val maxShortSide = com.mangavision.pro.util.Prefs(context).advanced().maxShortSide
        BatchState.setPhase(BatchState.Phase.RUNNING, "开始处理 $total 张图片")

        for (index in 0 until total) {
            // 取消检查
            if (BatchState.isCancelled()) {
                BatchState.setPhase(BatchState.Phase.CANCELLED, "已取消")
                return@withContext
            }
            // 暂停检查（原地等待，可被 resume 唤醒）
            while (BatchState.isPaused()) {
                currentCoroutineContext().ensureActive()
                if (BatchState.isCancelled()) {
                    BatchState.setPhase(BatchState.Phase.CANCELLED, "已取消")
                    return@withContext
                }
                kotlinx.coroutines.delay(400)
            }

            val item = scan.items[index]
            BatchState.setIndex(index)
            BatchState.updateItem(index) { it.copy(state = BatchState.ItemStatus.State.RUNNING) }
            BatchState.setCurrentName(item.displayName)
            BatchState.setMessage("第 ${index + 1}/$total 张：${item.displayName}")

            try {
                // ===== 1. 加载 =====
                val bmp = BitmapLoader.loadSampled(context, item.uri, maxShortSide)
                if (bmp == null) {
                    BatchState.updateItem(index) {
                        it.copy(state = BatchState.ItemStatus.State.SKIPPED, message = "加载失败")
                    }
                    BatchState.incSkipped()
                    continue
                }

                // ===== 2. 处理 =====
                val outcome = orchestrator.processPage(bmp, options)
                bmp.recycle()

                if (!outcome.success || outcome.output == null) {
                    // 重要：失败时仍会返回原图，不能当作空白页处理
                    val baseMsg = outcome.error ?: "处理失败"
                    val le = outcome.stats.lastError
                    val msg = if (le.isNotBlank() && !baseMsg.contains(le)) "$baseMsg｜$le" else baseMsg
                    // 识别0框=OCR失败（可重试）；其余按网络类失败
                    val kind = if (outcome.stats.detected == 0)
                        BatchState.FailKind.OCR else BatchState.FailKind.NETWORK
                    if (outcome.output != null) {
                        // 有输出（原图兜底）→ 仍然写入磁盘，用户至少拿到未损坏的图
                        val outUri0 = ImageScanner.createOutputFile(
                            context, outRoot, item.relativePath,
                            subDir = BatchState.batchSubDir,
                            keepSubDirs = BatchState.multiFolderBatch
                        )
                        if (outUri0 != null) {
                            try {
                                context.contentResolver.openOutputStream(outUri0)?.use { os ->
                                    outcome.output.compress(
                                        android.graphics.Bitmap.CompressFormat.PNG, 100, os
                                    )
                                }
                            } catch (_: Exception) {}
                        }
                        outcome.output.recycle()
                        BatchState.updateItem(index) {
                            it.copy(
                                state = BatchState.ItemStatus.State.FAILED,
                                message = msg,
                                failKind = kind
                            )
                        }
                        BatchState.incFailed()
                    } else {
                        BatchState.updateItem(index) {
                            it.copy(
                                state = BatchState.ItemStatus.State.FAILED,
                                message = msg,
                                failKind = kind
                            )
                        }
                        BatchState.incFailed()
                    }
                    continue
                }

                // ===== 3. 立即写盘（保持相对目录结构） =====
                val outUri = ImageScanner.createOutputFile(
                    context, outRoot, item.relativePath,
                    subDir = BatchState.batchSubDir,
                    keepSubDirs = BatchState.multiFolderBatch
                )
                if (outUri == null) {
                    BatchState.updateItem(index) {
                        it.copy(
                            state = BatchState.ItemStatus.State.FAILED,
                            message = "写入失败",
                            failKind = BatchState.FailKind.IO
                        )
                    }
                    BatchState.incFailed()
                    outcome.output.recycle()
                    continue
                }

                val wrote = try {
                    context.contentResolver.openOutputStream(outUri)?.use { os ->
                        outcome.output.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os)
                        true
                    } ?: false
                } catch (e: Exception) {
                    false
                }
                outcome.output.recycle()

                if (wrote) {
                    // 诊断统计 + 分阶段耗时 + 失败原因
                    val s = outcome.stats
                    val diag = buildString {
                        append("识别${s.detected} 块${s.blocks} 译${s.translated} 画${s.drawn}")
                        append(" · OCR ${s.ocrMs}ms 翻译 ${s.translateMs}ms")
                        if (s.lastError.isNotBlank()) {
                            append("\n⚠ ").append(s.lastError)
                        }
                    }
                    BatchState.updateItem(index) {
                        it.copy(
                            state = BatchState.ItemStatus.State.SUCCESS,
                            message = diag
                        )
                    }
                    BatchState.incSuccess()
                } else {
                    BatchState.updateItem(index) {
                        it.copy(
                            state = BatchState.ItemStatus.State.FAILED,
                            message = "保存失败",
                            failKind = BatchState.FailKind.IO
                        )
                    }
                    BatchState.incFailed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                BatchState.updateItem(index) {
                    it.copy(
                        state = BatchState.ItemStatus.State.FAILED,
                        message = "内存不足",
                        failKind = BatchState.FailKind.MEMORY
                    )
                }
                BatchState.incFailed()
                System.gc()
            } catch (e: Exception) {
                BatchState.updateItem(index) {
                    it.copy(
                        state = BatchState.ItemStatus.State.FAILED,
                        message = e.message ?: "未知错误",
                        failKind = BatchState.FailKind.OTHER
                    )
                }
                BatchState.incFailed()
            } finally {
                // 每张处理完立即落盘快照，崩溃/被杀最多丢当前一张的进度
                BatchPersist.save(context)
            }
        }

        BatchState.setIndex(total)
        if (BatchState.isCancelled()) {
            BatchState.setPhase(BatchState.Phase.CANCELLED, "已取消")
        } else {
            // 零点击自动重试：按配置轮数对可恢复失败项自动重跑
            val rounds = com.mangavision.pro.util.Prefs(context).advanced().autoRetryRounds
            if (rounds > 0) autoRetryFailed(outRoot, rounds, maxShortSide)
            BatchState.setPhase(
                BatchState.Phase.DONE,
                "完成：成功 ${BatchState.totalSuccess}，失败 ${BatchState.totalFailed}，跳过 ${BatchState.totalSkipped}"
            )
        }
        // 批次已结束：清除快照，下次进入不再提示续传
        BatchPersist.clear(context)
    }

    /**
     * 批次结束后自动重试可恢复的失败项（零点击）。
     * 复用当前 orchestrator/options/outRoot，逐轮进行；成功则修正计数并写盘。
     */
    private suspend fun autoRetryFailed(outRoot: DocumentFile, rounds: Int, maxShortSide: Int) {
        for (round in 1..rounds) {
            if (BatchState.isCancelled()) return
            val failedIdx = BatchState.items.mapIndexedNotNull { i, it ->
                if (it.state == com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED && it.retryable) i else null
            }
            if (failedIdx.isEmpty()) return
            BatchState.setPhase(
                BatchState.Phase.RUNNING,
                "自动重试 第 ${round}/${rounds} 轮（${failedIdx.size} 张）"
            )
            for (index in failedIdx) {
                if (BatchState.isCancelled()) return
                val item = BatchState.itemAt(index) ?: continue
                BatchState.updateItem(index) {
                    it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.RUNNING, message = "自动重试中…${round}")
                }
                try {
                    val bmp = com.mangavision.pro.util.BitmapLoader.loadSampled(context, item.uri, maxShortSide)
                    if (bmp == null) {
                        BatchState.updateItem(index) { it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED, message = "加载失败") }
                        continue
                    }
                    val outcome = orchestrator.processPage(bmp, options)
                    bmp.recycle()
                    if (outcome.success && outcome.output != null) {
                        val outUri = ImageScanner.createOutputFile(
                            context, outRoot, item.relativePath,
                            subDir = BatchState.batchSubDir,
                            keepSubDirs = BatchState.multiFolderBatch
                        )
                        val wrote = outUri != null && try {
                            context.contentResolver.openOutputStream(outUri)?.use { os ->
                                outcome.output.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os)
                            } != null
                        } catch (_: Exception) { false }
                        outcome.output.recycle()
                        if (wrote) {
                            BatchState.updateItem(index) {
                                it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.SUCCESS, message = "自动重试成功（第 ${round} 轮）")
                            }
                            BatchState.markRecovered()
                        } else {
                            BatchState.updateItem(index) {
                                it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED, message = "写入失败", failKind = BatchState.FailKind.IO)
                            }
                        }
                    } else {
                        val le = outcome.stats.lastError
                        val base = outcome.error ?: "处理失败"
                        val msg = if (le.isNotBlank() && !base.contains(le)) "$base｜$le" else base
                        BatchState.updateItem(index) {
                            it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED, message = msg)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    BatchState.updateItem(index) {
                        it.copy(state = com.mangavision.pro.batch.BatchState.ItemStatus.State.FAILED, message = e.message ?: "重试异常")
                    }
                }
            }
        }
    }
}
