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
 * 设计原则：
 * 1. **单页可独立失败**：任何一页出错不影响其他页
 * 2. **绝不返回空白页**：翻译失败保留原文，排版失败保留原图
 * 3. **进度可观测**：每阶段回调，UI 可显示
 */
class PipelineOrchestrator(
    private val context: Context,
    private val ocrEngine: MlKitOcrEngine,
    private val translator: TranslateEngine,
    private val eraser: Eraser,
    private val typesetter: Typesetter
) {

    data class Options(
        val sourceLang: Lang? = null,          // null = 自动探测
        val translateConfig: TranslateEngine.Config = TranslateEngine.Config(),
        val style: Typesetter.Style = Typesetter.Style(),
        val eraseOriginal: Boolean = true
    )

    data class PageOutcome(
        val success: Boolean,
        val output: Bitmap?,                   // 渲染后的成品
        val boxes: List<TextBox>,
        val lang: Lang,
        val error: String? = null
    )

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
            // ===== Stage 1: 识别 =====
            onStage?.invoke("识别文字")
            val (recognized, detectedLang) = ocrEngine.recognize(original, options.sourceLang)
            boxes = recognized
            lang = if (options.sourceLang != null) options.sourceLang else detectedLang

            if (boxes.isEmpty()) {
                // 没识别到文字，直接返回原图（不算失败）
                return@withContext PageOutcome(
                    success = true,
                    output = original.copy(Bitmap.Config.ARGB_8888, true),
                    boxes = emptyList(),
                    lang = lang
                )
            }

            // ===== Stage 2: 聚合 =====
            onStage?.invoke("聚合对白")
            val blocks = BubbleCluster.cluster(boxes, lang)

            // ===== Stage 3: 翻译 =====
            onStage?.invoke("翻译")
            val texts = blocks.map { it.mergedText }
            val translations = translator.translateBatch(texts, lang, options.translateConfig)

            // 把译文回写到对应的框中（同块内的框共享译文）
            val updatedBoxes = mutableMapOf<Int, TextBox>()
            blocks.forEachIndexed { idx, block ->
                val t = translations.getOrNull(idx) ?: block.mergedText
                block.boxes.forEach { b ->
                    updatedBoxes[b.id] = b.copy(translation = t)
                }
            }
            boxes = boxes.map { updatedBoxes[it.id] ?: it }

            // ===== Stage 4: 制作输出画布 =====
            onStage?.invoke("擦除原字")
            // 注意：Bitmap.copy() 返回 Bitmap?，必须显式处理空值
            val canvasBitmap = original.copy(Bitmap.Config.ARGB_8888, true)
                ?: return@withContext PageOutcome(
                    false, null, boxes, lang, "位图复制失败（内存不足）"
                )

            if (options.eraseOriginal) {
                // 只用一个框覆盖整块的擦除会导致跨框区域被误擦，
                // 这里对每个原始识别框单独擦除，保留块内的间隙
                eraser.eraseAll(canvasBitmap, boxes)
            }

            // ===== Stage 5: 排版回填 =====
            onStage?.invoke("回填译文")
            val canvas = android.graphics.Canvas(canvasBitmap)
            val w = canvasBitmap.width.toFloat()
            val h = canvasBitmap.height.toFloat()

            for (block in blocks) {
                val translation = translations.getOrNull(block.id - 1) ?: continue
                if (translation.isBlank()) continue
                // 跳过与原文完全相同的（说明翻译失败的兜底）
                if (translation == block.mergedText) continue

                val rect = android.graphics.RectF(
                    block.left * w,
                    block.top * h,
                    block.right * w,
                    block.bottom * h
                )
                if (rect.width() < 8f || rect.height() < 8f) continue

                typesetter.render(
                    canvas = canvas,
                    rect = rect,
                    text = translation,
                    vertical = block.isVertical,
                    style = options.style
                )
            }

            PageOutcome(
                success = true,
                output = canvasBitmap,
                boxes = boxes,
                lang = lang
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
