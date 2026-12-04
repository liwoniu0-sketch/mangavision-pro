package com.mangavision.pro.engine

import com.mangavision.pro.model.Lang
import com.mangavision.pro.model.TextBox
import kotlin.math.max
import kotlin.math.min

/**
 * 对白块聚合引擎。
 *
 * 为什么必须聚合：
 * 日漫一句台词常被拆进 2~3 个气泡，且日语把动词放在句尾。
 * 若逐个气泡单独翻译，每一片都会语法残缺，译文读不通。
 *
 * 聚合规则：
 * 1. 同一气泡内的多行 → 必然合并
 * 2. 垂直间距小且水平重叠 → 视为同一气泡的上下行，合并
 * 3. 合并后尺寸超限 → 回退为独立块（防止吞掉整页）
 * 4. 日漫按从右到左、从上到下排序；其他语种从左到右
 */
object BubbleCluster {

    /** 一个聚合后的对白块 */
    data class DialogueBlock(
        val id: Int,
        val boxes: List<TextBox>,
        val mergedText: String,
        val isVertical: Boolean
    ) {
        val left: Float get() = boxes.minOf { it.left }
        val top: Float get() = boxes.minOf { it.top }
        val right: Float get() = boxes.maxOf { it.right }
        val bottom: Float get() = boxes.maxOf { it.bottom }
    }

    /** 合并后允许的最大尺寸（归一化），超出则不合并，防止误吞整页 */
    private const val MAX_W = 0.82f
    private const val MAX_H = 0.55f

    fun cluster(boxes: List<TextBox>, lang: Lang): List<DialogueBlock> {
        if (boxes.isEmpty()) return emptyList()
        if (boxes.size == 1) {
            val b = boxes[0]
            return listOf(DialogueBlock(1, listOf(b), b.original, b.isVertical))
        }

        val used = BooleanArray(boxes.size)
        val blocks = mutableListOf<DialogueBlock>()

        for (i in boxes.indices) {
            if (used[i]) continue
            used[i] = true
            val group = mutableListOf(boxes[i])

            var grew = true
            while (grew) {
                grew = false
                val gLeft = group.minOf { it.left }
                val gTop = group.minOf { it.top }
                val gRight = group.maxOf { it.right }
                val gBottom = group.maxOf { it.bottom }
                val avgH = group.map { it.height }.average().toFloat().coerceAtLeast(0.001f)

                for (j in boxes.indices) {
                    if (used[j]) continue
                    val c = boxes[j]

                    // 垂直间距（归一化后按平均字高衡量）
                    val vGap = when {
                        c.top > gBottom -> c.top - gBottom
                        c.bottom < gTop -> gTop - c.bottom
                        else -> 0f
                    }
                    // 水平重叠比例
                    val hOverlap = max(0f, min(gRight, c.right) - max(gLeft, c.left))
                    val minW = min(gRight - gLeft, c.width).coerceAtLeast(0.001f)
                    val hOverlapRatio = hOverlap / minW

                    // 判定同一气泡的上下行：垂直紧邻 + 水平高度重叠
                    val sameBubble = vGap < avgH * 1.1f && hOverlapRatio > 0.55f

                    if (sameBubble) {
                        val nLeft = min(gLeft, c.left)
                        val nTop = min(gTop, c.top)
                        val nRight = max(gRight, c.right)
                        val nBottom = max(gBottom, c.bottom)
                        val nW = nRight - nLeft
                        val nH = nBottom - nTop
                        // 尺寸护栏
                        if (nW <= MAX_W && nH <= MAX_H) {
                            group.add(c)
                            used[j] = true
                            grew = true
                        }
                    }
                }
            }

            // 排序：日漫从右到左，其他从左到右；同列内从上到下
            val sorted = sortByReadingOrder(group, lang)
            val text = joinText(sorted)
            if (text.isNotBlank()) {
                blocks.add(
                    DialogueBlock(
                        id = blocks.size + 1,
                        boxes = sorted,
                        mergedText = text,
                        isVertical = sorted.count { it.isVertical } > sorted.size / 2
                    )
                )
            }
        }

        // 块之间也按阅读序排序，保证翻译输出顺序符合阅读习惯
        return blocks.sortedWith(
            compareBy<DialogueBlock> { quantize(it.top) }
                .thenBy {
                    if (lang == Lang.JAPANESE) -it.left else it.left
                }
        ).mapIndexed { idx, b -> b.copy(id = idx + 1) }
    }

    private fun sortByReadingOrder(group: List<TextBox>, lang: Lang): List<TextBox> {
        return if (lang == Lang.JAPANESE) {
            // 日漫：列从右到左；同一列内从上到下
            group.sortedWith(compareByDescending<TextBox> { it.centerX }.thenBy { it.top })
        } else {
            group.sortedWith(compareBy<TextBox> { it.top }.thenBy { it.left })
        }
    }

    /**
     * 拼接文本。
     * 中文/日文直接连（无空格）；拉丁语系加空格。
     */
    private fun joinText(group: List<TextBox>): String {
        if (group.isEmpty()) return ""
        val sb = StringBuilder()
        var prev: TextBox? = null
        for (b in group) {
            val t = b.original.trim()
            if (t.isEmpty()) continue
            if (prev != null) {
                val needSpace = needsSpace(prev.original, t)
                if (needSpace) sb.append(' ')
            }
            sb.append(t)
            prev = b
        }
        return sb.toString().trim()
    }

    /** 判断两段文本之间是否需要空格：CJK 之间不需要，拉丁之间需要 */
    private fun needsSpace(prev: String, next: String): Boolean {
        val a = prev.trim().lastOrNull() ?: return false
        val b = next.trim().firstOrNull() ?: return false
        val aCjk = isCjk(a)
        val bCjk = isCjk(b)
        if (aCjk || bCjk) return false
        return true
    }

    private fun isCjk(ch: Char): Boolean =
        ch.code in 0x3000..0x9FFF || ch.code in 0xAC00..0xD7AF || ch.code in 0xFF00..0xFFEF

    /** 把 y 坐标量化成行带，容忍小幅抖动 */
    private fun quantize(v: Float): Int = (v * 40f).toInt()
}
