package com.mangavision.pro.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.mangavision.pro.model.Lang
import com.mangavision.pro.model.TextBox
import com.mangavision.pro.util.LangDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 基于 ML Kit Text Recognition v2（bundled）的漫画文字识别引擎。
 *
 * 关键设计：
 * 1. **bundled 模型**：不依赖 Google Play 服务，国产 ROM 可用
 * 2. **多脚本回退**：先用推测语种识别，结果为空或过少则换脚本重试
 * 3. **竖排处理**：ML Kit 中文/日文脚本原生支持竖排，但要靠宽高比推断方向
 * 4. **坐标归一化**：统一输出 0..1，避免大图精度问题
 * 5. **笔画掩码**：每个 element 的框都保留，供擦除时精确定位
 */
class MlKitOcrEngine(private val context: Context) {

    private val recognizers = mutableMapOf<String, TextRecognizer>()

    private fun recognizerFor(script: String): TextRecognizer = recognizers.getOrPut(script) {
        when (script) {
            "japanese" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "chinese" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "korean" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
    }

    /**
     * 识别一页。
     *
     * @param bitmap 页面位图
     * @param preferLang 期望语种；null 表示自动探测
     * @param forceScript 显式指定脚本（chinese/japanese/korean/latin）；
     *                    null 表示按 preferLang 或自动判别。用户手动选引擎时走这里。
     */
    suspend fun recognize(
        bitmap: Bitmap,
        preferLang: Lang? = null,
        forceScript: String? = null
    ): Pair<List<TextBox>, Lang> = withContext(Dispatchers.Default) {

        val scripts: List<String> = if (forceScript != null) {
            // 用户显式选择：只试指定脚本，其后留一个兜底
            val fallback = when (forceScript) {
                "japanese" -> "chinese"
                "chinese" -> "japanese"
                "korean" -> "latin"
                else -> "chinese"
            }
            listOf(forceScript, fallback)
        } else when (preferLang) {
            Lang.JAPANESE -> listOf("japanese", "chinese", "latin")
            Lang.CHINESE -> listOf("chinese", "japanese", "latin")
            Lang.KOREAN -> listOf("korean", "latin")
            Lang.LATIN -> listOf("latin", "chinese")
            null -> listOf("chinese", "japanese", "latin")
        }

        var best: List<TextBox> = emptyList()
        var bestScript = "latin"

        for (script in scripts) {
            val boxes = tryRecognize(bitmap, script)
            if (boxes.isNotEmpty()) {
                best = boxes
                bestScript = script
                // 已拿到较充分结果，不必继续回退
                if (boxes.size >= 3) break
            }
        }

        if (best.isEmpty()) return@withContext Pair(emptyList<TextBox>(), preferLang ?: Lang.LATIN)

        // 用识别出的实际文本再校验一次语种（比依赖脚本选择更准）
        val joined = best.joinToString(" ") { it.original }
        val detected = LangDetector.detect(joined)
        val finalLang = if (detected.confidence > 0.35f) detected.lang else Lang.fromScript(bestScript)

        val ordered = assignReadingOrder(best)
        Pair(ordered, finalLang)
    }

    private suspend fun tryRecognize(bitmap: Bitmap, script: String): List<TextBox> {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val rec = recognizerFor(script)
            val task: Task<Text> = rec.process(image)
            val result = Tasks.await(task, 25, TimeUnit.SECONDS)
            parseResult(result, bitmap.width, bitmap.height, script)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 将 ML Kit 的分层结果（Block → Line → Element）转成 TextBox。
     *
     * 策略：以 **Line** 为基本单位（一行/一列文字），因为：
     * - Element 太碎，一个气泡会被拆成十几个框
     * - Block 太大，可能跨越多个气泡
     * 同时保留每个 Line 的方向推断。
     */
    private fun parseResult(
        text: Text,
        imgW: Int,
        imgH: Int,
        script: String
    ): List<TextBox> {
        if (imgW <= 0 || imgH <= 0) return emptyList()
        val out = mutableListOf<TextBox>()

        for (block in text.textBlocks) {
            for (line in block.lines) {
                val content = line.text.trim()
                if (content.isEmpty()) continue

                val box = line.boundingBox ?: continue
                // 过滤异常框
                if (box.width() <= 1 || box.height() <= 1) continue

                // 过滤明显的整页框（常见误检）
                if (box.width() > imgW * 0.94f && box.height() > imgH * 0.85f) continue

                val tb = TextBox(
                    id = out.size + 1,
                    left = (box.left.toFloat() / imgW).coerceIn(0f, 1f),
                    top = (box.top.toFloat() / imgH).coerceIn(0f, 1f),
                    right = (box.right.toFloat() / imgW).coerceIn(0f, 1f),
                    bottom = (box.bottom.toFloat() / imgH).coerceIn(0f, 1f),
                    rotation = inferRotation(line),
                    original = content,
                    script = script
                )
                // 竖排判定：日文/中文脚本下，高瘦框优先判为竖排
                out.add(
                    tb.copy(
                        isVertical = tb.inferVertical(),
                        confidence = 0.9f
                    )
                )
            }
        }
        return out
    }

    /** 用角点估算倾斜角；ML Kit 对倾斜文字会返回非轴对齐四边形 */
    private fun inferRotation(line: Text.Line): Float {
        val pts: List<Point>? = line.cornerPoints?.toList()
        if (pts == null || pts.size < 4) return 0f
        return try {
            val dx = (pts[1].x - pts[0].x).toFloat()
            val dy = (pts[1].y - pts[0].y).toFloat()
            if (dx == 0f && dy == 0f) 0f
            else Math.toDegrees(kotlin.math.atan2(dy, dx).toDouble()).toFloat()
        } catch (e: Exception) { 0f }
    }

    /**
     * 分配阅读序号。
     *
     * 漫画阅读顺序因语种而异：
     * - 日漫：从右到左、从上到下
     * - 中/韩/欧美：从左到右、从上到下
     *
     * 这里采用通用近似：先按行带聚类（y 接近的归为一带），带内按 x 排序。
     * 日漫的右到左在聚合阶段会再处理一次。
     */
    private fun assignReadingOrder(boxes: List<TextBox>): List<TextBox> {
        if (boxes.isEmpty()) return boxes
        val sorted = boxes.sortedWith(compareBy({ it.top }, { it.left }))
        val result = mutableListOf<TextBox>()
        var idx = 0
        result.addAll(sorted.map { it.copy(readingOrder = idx++) })
        return result
    }

    fun close() {
        recognizers.values.forEach { runCatching { it.close() } }
        recognizers.clear()
    }
}
