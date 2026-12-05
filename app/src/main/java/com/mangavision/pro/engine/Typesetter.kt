package com.mangavision.pro.engine

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.max
import kotlin.math.min

/**
 * 译文排版渲染器。
 *
 * 本项目最复杂的模块。Android 的 StaticLayout **不支持 CJK 竖排**，
 * 必须自行逐字绘制。
 *
 * 核心能力：
 * 1. 横排：StaticLayout + 二分搜索字号，保证不溢出
 * 2. 竖排：逐字绘制，列从右至左，标点位置校正
 * 3. 气泡底色：取原区域中位数色，保持视觉一致
 *
 * 竖排必须处理的三个坑（社区实测）：
 * - 长音符「ー」在竖排中需旋转 90°，否则显示为错误横线
 * - 中文标点「，。！？」在竖排中位置应在右上角
 * - 相邻竖排列间距约半个字宽，过宽会撑破气泡
 */
class Typesetter {

    data class Style(
        val textColor: Int = Color.parseColor("#1A1A1A"),
        val bgColor: Int = Color.WHITE,
        val bgAlpha: Int = 235,
        val drawBackground: Boolean = true,
        val minTextSize: Float = 10f,
        val maxTextSize: Float = 96f,
        /** 译文最小渲染字号(px)，0=关闭。强制不小于此字号，即使溢出原文字框 */
        val minRenderSize: Float = 0f,
        /** 底色框是否随放大的文字一起扩展 */
        val bgExpand: Boolean = false,
        val cornerRadius: Float = 8f,
        val padding: Float = 4f,
        val bold: Boolean = true,
        /** 是否允许竖排输出。日漫建议 true */
        val allowVertical: Boolean = true
    )

    /**
     * 在画布上渲染一个对白块。
     *
     * @return true 表示确实绘制了文字，false 表示被跳过（区域过小等，调用方可据此兜底）
     */
    fun render(
        canvas: Canvas,
        rect: RectF,
        text: String,
        vertical: Boolean,
        style: Style
    ): Boolean {
        if (text.isBlank() || rect.width() < 4f || rect.height() < 4f) return false

        // 可选：底色框随放大的文字一起扩展，让溢出到框外的字仍有底色衬托
        val renderRect = if (style.bgExpand && style.minRenderSize > 0f) {
            val padX = max(rect.width() * 0.3f, style.minRenderSize * 2f)
            val padY = max(rect.height() * 0.3f, style.minRenderSize)
            RectF(
                rect.left - padX, rect.top - padY,
                rect.right + padX, rect.bottom + padY * 2f
            )
        } else rect

        // 1) 背景（可取色覆盖，这里用纯色；实际取色在 eraser 中做）
        if (style.drawBackground) {
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = style.bgColor
                alpha = style.bgAlpha
                this.style = Paint.Style.FILL
            }
            val r = min(style.cornerRadius, min(renderRect.width(), renderRect.height()) / 4f)
            canvas.drawRoundRect(renderRect, r, r, bg)
        }

        // 2) 文字
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = style.textColor
            typeface = if (style.bold)
                Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            else Typeface.DEFAULT
        }

        val inner = RectF(
            renderRect.left + style.padding,
            renderRect.top + style.padding,
            renderRect.right - style.padding,
            renderRect.bottom - style.padding
        )
        if (inner.width() <= 2f || inner.height() <= 2f) return false

        return try {
            if (vertical && style.allowVertical) {
                drawVertical(canvas, text, inner, paint, style)
            } else {
                drawHorizontal(canvas, text, inner, paint, style)
            }
            true
        } catch (e: Exception) {
            // 单个块渲染失败不影响整页
            false
        }
    }

    /** 横排：二分搜索字号，保证文本完整落入区域 */
    private fun drawHorizontal(
        canvas: Canvas,
        text: String,
        area: RectF,
        paint: TextPaint,
        style: Style
    ) {
        // 强制最小字号模式：字号下限抬到 minRenderSize，允许溢出原文字框
        val forceSize = style.minRenderSize > 0f
        var lo = if (forceSize) max(style.minTextSize, style.minRenderSize) else style.minTextSize
        var hi = if (forceSize) max(style.maxTextSize, lo) else min(style.maxTextSize, area.height())
        var best: StaticLayout? = null
        var bestSize = lo

        // 可用高度：强制模式下放宽到能容纳下限字号，避免二分一直压到很小
        val usableH = if (forceSize) max(area.height(), lo * 2.2f) else area.height()

        for (i in 0 until 12) {
            if (hi - lo < 0.5f) break
            val mid = (lo + hi) / 2f
            val layout = buildLayout(text, mid, area.width().toInt(), paint)
            if (layout.height <= usableH) {
                best = layout
                bestSize = mid
                lo = mid
            } else {
                hi = mid
            }
        }

        val layout = best ?: buildLayout(text, lo, area.width().toInt(), paint).also {
            bestSize = lo
        }
        paint.textSize = bestSize

        val y = area.top + max(0f, (usableH - layout.height) / 2f)
        canvas.save()
        // 强制模式：裁切区向外扩展，容纳溢出文字；否则维持原框
        if (forceSize && !style.bgExpand) {
            // 背景未扩展时，绘制端自己扩大裁切区容纳溢出文字
            val padX = max(area.width() * 0.3f, bestSize * 2f)
            val zoomPadY = max(area.height() * 0.3f, bestSize)
            canvas.clipRect(
                area.left - padX, area.top - zoomPadY,
                area.right + padX, area.bottom + zoomPadY * 2f
            )
            val drawX = area.left - padX + (area.width() + padX * 2f - layout.width) / 2f
            canvas.translate(drawX, y)
        } else if (forceSize && style.bgExpand) {
            // 背景已随 renderRect 扩展，裁切区取当前 area 即可，避免叠加偏移
            canvas.clipRect(area)
            canvas.translate(area.left, y)
        } else {
            canvas.clipRect(area)
            canvas.translate(area.left, y)
        }
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildLayout(text: String, size: Float, width: Int, paint: TextPaint): StaticLayout {
        paint.textSize = size
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.12f)
            .setIncludePad(false)
            .build()
    }

    /**
     * 竖排：逐字绘制，列从右至左。
     *
     * 算法：
     * 1. 按字号推算列宽 = size * 1.05
     * 2. 计算每列可容纳字数 = floor(area.height / size)
     * 3. 从最右列向左排列
     * 4. 特殊字符（标点、长音符、括号）做旋转/位移校正
     */
    private fun drawVertical(
        canvas: Canvas,
        text: String,
        area: RectF,
        paint: TextPaint,
        style: Style
    ) {
        // 强制最小字号模式：下限抬到 minRenderSize，允许溢出原文字框
        val forceSize = style.minRenderSize > 0f
        val minSize = if (forceSize) max(style.minTextSize, style.minRenderSize) else style.minTextSize
        // 强制模式下可用高度放宽，避免字号被小框压住
        val usableH = if (forceSize) max(area.height(), minSize * 2.2f) else area.height()
        var size = if (forceSize) max(style.maxTextSize, minSize) else min(style.maxTextSize, area.height())
        var charsPerCol = 1
        var cols = 0

        while (size > minSize) {
            paint.textSize = size
            charsPerCol = max(1, (usableH / size).toInt())
            cols = (text.length + charsPerCol - 1) / charsPerCol
            val neededWidth = cols * size * 1.05f
            if (neededWidth <= area.width()) break
            size -= 1f
        }

        paint.textSize = size
        val colWidth = size * 1.05f
        charsPerCol = max(1, (usableH / size).toInt())
        cols = (text.length + charsPerCol - 1) / charsPerCol

        // 强制模式下不再压缩列宽到原框内；否则维持原逻辑
        val availW = area.width()
        val totalW = cols * colWidth
        val scale = if (!forceSize && totalW > availW) availW / totalW else 1f

        canvas.save()
        if (forceSize && !style.bgExpand) {
            val padX = max(area.width() * 0.3f, size * 2f)
            val padY = max(area.height() * 0.3f, size)
            canvas.clipRect(
                area.left - padX, area.top - padY,
                area.right + padX, area.bottom + padY * 2f
            )
        } else {
            canvas.clipRect(area)
        }

        var charIndex = 0
        for (c in 0 until cols) {
            if (charIndex >= text.length) break
            // 列从右至左
            val colRight = area.right - c * colWidth * scale
            val colLeft = colRight - colWidth * scale
            val centerX = (colLeft + colRight) / 2f

            for (r in 0 until charsPerCol) {
                if (charIndex >= text.length) break
                val ch = text[charIndex]
                charIndex++

                // 跳过换行符
                if (ch == '\n') continue

                val y = area.top + r * size + size

                drawVerticalChar(canvas, ch, centerX, y, size, paint)
            }
        }
        canvas.restore()
    }

    /** 绘制单个竖排字符，处理特殊符号的旋转与位移 */
    private fun drawVerticalChar(
        canvas: Canvas,
        ch: Char,
        centerX: Float,
        baselineY: Float,
        size: Float,
        paint: TextPaint
    ) {
        val w = paint.measureText(ch.toString())

        when {
            // 长音符「ー」：竖排中应为竖线，需旋转 90°
            ch == 'ー' || ch == '—' || ch == '-' -> {
                canvas.save()
                canvas.rotate(90f, centerX, baselineY - size / 2f)
                canvas.drawText(ch.toString(), centerX - w / 2f, baselineY, paint)
                canvas.restore()
            }
            // 中文标点在竖排中的位置：移至字符框右上
            ch == '，' || ch == '、' -> {
                canvas.drawText(ch.toString(), centerX - w / 2f, baselineY - size * 0.62f, paint)
            }
            ch == '。' || ch == '.' -> {
                canvas.drawText(ch.toString(), centerX - w / 2f, baselineY - size * 0.62f, paint)
            }
            // 括号在竖排中旋转 90°
            ch == '（' || ch == '）' || ch == '(' || ch == ')' -> {
                canvas.save()
                canvas.rotate(90f, centerX, baselineY - size / 2f)
                canvas.drawText(ch.toString(), centerX - w / 2f, baselineY, paint)
                canvas.restore()
            }
            // 普通字符：水平居中绘制
            else -> {
                canvas.drawText(ch.toString(), centerX - w / 2f, baselineY, paint)
            }
        }
    }
}
