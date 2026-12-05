package com.mangavision.pro.engine

import android.content.Context
import android.graphics.Bitmap
import com.mangavision.pro.model.Lang
import com.mangavision.pro.model.TextBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 七阶段翻译流水线编排器。
 *
 * 全流程：
 *   decode → detect+recognize(ML Kit) → cluster → translate → erase → typeset
 *
 * ============================================================
 * ⚠️ v2.4.0 关键缺陷修复记录
 * ============================================================
 * **问题**：汉化后文字位置变成空白，译文完全没画上。
 *
 * **真实原因**（原第 118 行）：
 * ```
 * if (translation == block.mergedText) continue   // 跳过"翻译失败"的块
 * ```
 * 翻译失败时 TranslateEngine 会回落原文，于是 translation == mergedText，
 * 这里就 continue 跳过绘制。**但此时擦除已经执行完毕** →
 * 原字被擦掉、译文没画上 → 变成一片空白。
 *
 * **修复策略（三重保险）**：
 * 1. **擦除与绘制解耦**：只擦除"确认有译文"的框，无译文的框保持原样不擦
 * 2. **绘制无条件执行**：只要有文本就画，绝不跳过
 * 3. **兜底回退**：若最终一个块都没画上，返回原图而非被擦白的图
 * ============================================================
 */
class PipelineOrchestrator(
    private val context: Context,
    private val ocrEngine: MlKitOcrEngine,
    private val translator: TranslateEngine,
    private val eraser: Eraser,
    private val typesetter: Typesetter
) {

    /** OCR.space 在线引擎，按需懒加载 */
    private val ocrSpaceEngine by lazy { OcrSpaceEngine() }

    data class Options(
        val sourceLang: Lang? = null,          // null = 自动探测
        val translateConfig: TranslateEngine.Config = TranslateEngine.Config(),
        val style: Typesetter.Style = Typesetter.Style(),
        val eraseOriginal: Boolean = true,
        /** 用户选择的 OCR 引擎 */
        val ocrProvider: EngineCatalog.OcrProvider = EngineCatalog.OcrProvider.AUTO,
        /** 用户选择的翻译引擎 */
        val translateProvider: EngineCatalog.TranslateProvider =
            EngineCatalog.TranslateProvider.AUTO,
        /** OCR.space 自定义 Key（可为空） */
        val ocrSpaceKey: String = "",
        /** 是否翻译拟声词（默认关） */
        val translateSfx: Boolean = false
    )

    data class PageOutcome(
        val success: Boolean,
        val output: Bitmap?,                   // 渲染后的成品
        val boxes: List<TextBox>,
        val lang: Lang,
        val error: String? = null,
        /** 诊断信息：识别数 / 翻译成功数 / 实际绘制数 */
        val stats: Stats = Stats()
    ) {
        data class Stats(
            val detected: Int = 0,
            val blocks: Int = 0,
            val translated: Int = 0,
            val drawn: Int = 0,
            /** 各阶段耗时（毫秒） */
            val ocrMs: Long = 0,
            val translateMs: Long = 0,
            val totalMs: Long = 0,
            /** 最近一次失败原因 */
            val lastError: String = ""
        )
    }

    /**
     * 处理单页。
     *
     * @param original 原图（调用方负责管理生命周期）
     */
    suspend fun processPage(
        original: Bitmap,
        options: Options,
        onStage: ((String) -> Unit)? = null
    ): PageOutcome = withContext(Dispatchers.Default) {

        var boxes: List<TextBox> = emptyList()
        var lang: Lang = options.sourceLang ?: Lang.LATIN

        try {
            // ===== Stage 1: 识别（按用户选择的 OCR 引擎）=====
            onStage?.invoke("识别文字")
            val tStart = System.currentTimeMillis()
            val recognized: List<TextBox>
            val detectedLang: Lang

            when (options.ocrProvider) {
                EngineCatalog.OcrProvider.OCRSPACE -> {
                    // 纯在线引擎
                    val srcLang = options.sourceLang ?: Lang.JAPANESE
                    recognized = ocrSpaceEngine.recognize(
                        original, options.ocrSpaceKey, srcLang
                    )
                    detectedLang = srcLang
                }
                EngineCatalog.OcrProvider.HYBRID -> {
                    // 先本地，再用云端补漏
                    val srcLang = options.sourceLang ?: Lang.JAPANESE
                    val local = ocrEngine.recognize(original, srcLang, null)
                    val localBoxes = local.first
                    // 本地识别结果过少（<3 处）时认为漏检，用云端补
                    if (localBoxes.size < 3) {
                        val cloud = ocrSpaceEngine.recognize(
                            original, options.ocrSpaceKey, srcLang
                        )
                        // 云端结果更多则采用云端
                        recognized = if (cloud.size > localBoxes.size) cloud else localBoxes
                    } else {
                        recognized = localBoxes
                    }
                    detectedLang = local.second
                }
                else -> {
                    // ML Kit 离线：显式指定脚本或自动判别
                    val script = EngineCatalog.scriptFor(options.ocrProvider)
                    val presetLang = EngineCatalog.langFor(options.ocrProvider)
                        ?: options.sourceLang
                    val r = ocrEngine.recognize(original, presetLang, script)
                    recognized = r.first
                    detectedLang = r.second
                }
            }

            boxes = recognized
            lang = options.sourceLang ?: detectedLang

            if (boxes.isEmpty()) {
                // v4.6.4 修复：识别0框不再静默判成功。
                // 小字/模糊图易让 ML Kit 三个脚本全部超时(25s)或漏检，返回空列表。
                // 旧版当成"这张图没文字"→静默成功+原样输出，用户被"成功"误导。
                // 现在判为可重试失败+明确提示，输出原图兜底，交给重试机制再试。
                return@withContext PageOutcome(
                    success = false,
                    output = original.copy(Bitmap.Config.ARGB_8888, true) ?: original,
                    boxes = emptyList(),
                    lang = lang,
                    error = "未识别到文字（OCR超时或图片文字过小/模糊），已保留原图，建议重试",
                    stats = PageOutcome.Stats(detected = 0)
                )
            }

            // ===== Stage 2: 聚合 =====
            onStage?.invoke("聚合对白")
            var blocks = BubbleCluster.cluster(boxes, lang)

            // ⚠️ 关键优化：过滤拟声词/噪声，不送去翻译
            // 实测"识别58框→23块"，但实际气泡只有 10 个左右，
            // 多出来的都是拟声词和背景字，白白消耗翻译请求。
            if (!options.translateSfx) {
                val filtered = blocks.filterNot { translator.isSfxOrNoise(it.mergedText) }
                if (filtered.isNotEmpty()) {
                    blocks = filtered
                }
                // 若过滤后为空（整页都是拟声词），保留原样避免整页不处理
            }

            if (blocks.isEmpty()) {
                return@withContext PageOutcome(
                    true, original.copy(Bitmap.Config.ARGB_8888, true) ?: original,
                    boxes, lang, stats = PageOutcome.Stats(detected = boxes.size)
                )
            }

            // ===== Stage 3: 翻译 =====
            onStage?.invoke("翻译")
            val tTranslate = System.currentTimeMillis()
            val texts = blocks.map { it.mergedText }
            val translations = translator.translateBatch(texts, lang, options.translateConfig)
            val translateMs = System.currentTimeMillis() - tTranslate
            // 记录失败原因，供 UI 显示
            val lastErr = translator.getLastError()

            // 判定哪些块真正拿到了译文（区别于"回落原文"）
            val isRealTranslation = blocks.mapIndexed { idx, block ->
                val t = translations.getOrNull(idx)?.trim().orEmpty()
                t.isNotEmpty() && t != block.mergedText.trim()
            }
            val realTranslatedCount = isRealTranslation.count { it }

            // 把译文回写到框（仅用于展示/调试，擦除不依赖它）
            val updatedBoxes = mutableMapOf<Int, TextBox>()
            blocks.forEachIndexed { idx, block ->
                val t = translations.getOrNull(idx) ?: block.mergedText
                block.boxes.forEach { b -> updatedBoxes[b.id] = b.copy(translation = t) }
            }
            boxes = boxes.map { updatedBoxes[it.id] ?: it }

            // ===== 关键保护：翻译全部失败时不擦除，返回原图 =====
            // 只要有任意一块翻译成功，就继续渲染（未成功的块保留原文，不会被擦掉）
            if (realTranslatedCount == 0) {
                val safe = original.copy(Bitmap.Config.ARGB_8888, true) ?: original
                return@withContext PageOutcome(
                    success = false,
                    output = safe,
                    boxes = boxes,
                    lang = lang,
                    error = buildString {
                        append("翻译未成功（0/${blocks.size} 块）")
                        if (lastErr.isNotBlank()) append("：${lastErr}")
                        else append("（无明确错误码，建议检查接口地址/密钥/模型名）")
                    },
                    stats = PageOutcome.Stats(
                        detected = boxes.size,
                        blocks = blocks.size,
                        translated = 0,
                        drawn = 0
                    )
                )
            }

            // ===== Stage 4: 制作输出画布 =====
            val canvasBitmap = original.copy(Bitmap.Config.ARGB_8888, true)
                ?: return@withContext PageOutcome(
                    false, null, boxes, lang, "位图复制失败（内存不足）"
                )

            // ===== Stage 5: 擦除（仅擦"有真译文"的块）=====
            onStage?.invoke("擦除原字")
            if (options.eraseOriginal) {
                // 只擦除能画上译文的区域，避免擦了却没东西补
                val boxesToErase = mutableListOf<TextBox>()
                blocks.forEachIndexed { idx, block ->
                    if (isRealTranslation[idx]) {
                        boxesToErase.addAll(block.boxes)
                    }
                }
                if (boxesToErase.isNotEmpty()) {
                    eraser.eraseAll(canvasBitmap, boxesToErase)
                }
            }

            // ===== Stage 6: 排版回填（无条件绘制所有有译文的块）=====
            onStage?.invoke("回填译文")
            val canvas = android.graphics.Canvas(canvasBitmap)
            val w = canvasBitmap.width.toFloat()
            val h = canvasBitmap.height.toFloat()
            var drawnCount = 0

            for (i in blocks.indices) {
                val block = blocks[i]
                // 只画真正翻译成功的块（未成功的框根本没被擦，原文还在）
                if (!isRealTranslation[i]) continue

                val translation = translations.getOrNull(i)?.trim().orEmpty()
                if (translation.isEmpty()) continue

                val rect = android.graphics.RectF(
                    block.left * w,
                    block.top * h,
                    block.right * w,
                    block.bottom * h
                )
                if (rect.width() < 8f || rect.height() < 8f) continue

                val ok = typesetter.render(
                    canvas = canvas,
                    rect = rect,
                    text = translation,
                    vertical = block.isVertical,
                    style = options.style
                )
                if (ok) drawnCount++
            }

            // ===== 兜底：一个都没画上 → 返回原图，绝不给空白页 =====
            if (drawnCount == 0) {
                canvasBitmap.recycle()
                val safe = original.copy(Bitmap.Config.ARGB_8888, true) ?: original
                return@withContext PageOutcome(
                    success = false,
                    output = safe,
                    boxes = boxes,
                    lang = lang,
                    error = "译文渲染失败，已保留原图",
                    stats = PageOutcome.Stats(
                        detected = boxes.size,
                        blocks = blocks.size,
                        translated = realTranslatedCount,
                        drawn = 0
                    )
                )
            }

            PageOutcome(
                success = true,
                output = canvasBitmap,
                boxes = boxes,
                lang = lang,
                stats = PageOutcome.Stats(
                    detected = boxes.size,
                    blocks = blocks.size,
                    translated = realTranslatedCount,
                    drawn = drawnCount,
                    ocrMs = tTranslate - tStart,
                    translateMs = translateMs,
                    lastError = lastErr,
                    totalMs = System.currentTimeMillis() - tStart
                )
            )
        } catch (e: OutOfMemoryError) {
            PageOutcome(false, null, boxes, lang, "内存不足")
        } catch (e: Exception) {
            PageOutcome(false, null, boxes, lang, e.message ?: "处理失败")
        }
    }

    fun close() {
        ocrEngine.close()
    }
}
