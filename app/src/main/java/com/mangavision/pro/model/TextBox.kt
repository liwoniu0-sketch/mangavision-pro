package com.mangavision.pro.model

/**
 * 文字框（归一化坐标 0..1，避免大图精度丢失）
 * 相比 v1 的 0..1000 整数方案，浮点归一化在大图上更精确。
 */
data class TextBox(
    val id: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** 倾斜角（度），0 表示水平。竖排文字通常也返回 0，靠宽高比判断 */
    val rotation: Float = 0f,
    /** 是否为竖排（由宽高比 + 语种推断） */
    val isVertical: Boolean = false,
    val confidence: Float = 0f,
    /** 阅读序号，用于跨气泡聚合 */
    val readingOrder: Int = 0,
    /** 原文 */
    var original: String = "",
    /** 译文 */
    var translation: String = "",
    /** 识别所用脚本（latin/chinese/japanese/korean） */
    val script: String = "latin"
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val area: Float get() = width * height

    /** 竖排判定：明显高瘦，或宽高比接近单字宽度 */
    fun inferVertical(): Boolean {
        if (height <= 0f || width <= 0f) return false
        val ratio = height / width
        return ratio > 1.6f
    }

    fun expanded(dx: Float, dy: Float = dx): TextBox = copy(
        left = (left - dx).coerceIn(0f, 1f),
        top = (top - dy).coerceIn(0f, 1f),
        right = (right + dx).coerceIn(0f, 1f),
        bottom = (bottom + dy).coerceIn(0f, 1f)
    )
}

/** 一页的翻译结果 */
data class PageResult(
    val boxes: List<TextBox>,
    val language: String,
    val width: Int,
    val height: Int
)

/** 支持的语种 */
enum class Lang(val mlkitScript: String, val iso: String, val display: String) {
    JAPANESE("japanese", "ja", "日语"),
    CHINESE("chinese", "zh-CN", "中文"),
    KOREAN("korean", "ko", "韩语"),
    LATIN("latin", "en", "英语/拉丁");

    companion object {
        fun fromScript(script: String): Lang =
            entries.firstOrNull { it.mlkitScript == script } ?: LATIN
    }
}
