package com.mangavision.pro.util

import com.mangavision.pro.model.Lang

/**
 * 语种自动判别。
 *
 * 漫画混合语种场景下，不能靠用户逐页指定。策略：
 * 1. 统计 Unicode 区块占比（最可靠，不依赖任何网络/服务）
 * 2. 对整本漫画抽样判定，避免逐页重试
 *
 * 关键判断依据（按优先级）：
 * - 平假名/片假名占比 > 8%  → 日语（日语一定含假名，纯汉字日语极少）
 * - 谚文占比 > 10%          → 韩语
 * - 汉字占比 > 40% 且假名极少 → 中文
 * - 其余                    → 拉丁
 */
object LangDetector {

    data class Score(val lang: Lang, val confidence: Float, val detail: String)

    fun detect(text: String): Score {
        if (text.isBlank()) return Score(Lang.LATIN, 0f, "空文本")

        var kana = 0      // 平假名 + 片假名
        var han = 0       // 汉字
        var hangul = 0    // 谚文
        var latin = 0
        var total = 0

        for (ch in text) {
            if (ch.isWhitespace() || ch.isDigit()) continue
            total++
            when {
                ch.code in 0x3040..0x309F -> kana++      // 平假名
                ch.code in 0x30A0..0x30FF -> kana++      // 片假名
                ch.code in 0x4E00..0x9FFF -> han++       // CJK 统一汉字
                ch.code in 0x3400..0x4DBF -> han++       // 扩展 A
                ch.code in 0xAC00..0xD7AF -> hangul++    // 谚文音节
                ch.code in 0x1100..0x11FF -> hangul++    // 谚文字母
                ch.code in 0x0041..0x007A -> latin++     // ASCII 字母
                else -> { /* 标点等忽略 */ }
            }
        }

        if (total == 0) return Score(Lang.LATIN, 0f, "无有效字符")

        val kanaR = kana.toFloat() / total
        val hanR = han.toFloat() / total
        val hangulR = hangul.toFloat() / total
        val latinR = latin.toFloat() / total

        return when {
            kanaR > 0.08f ->
                Score(Lang.JAPANESE, (kanaR * 3f).coerceAtMost(1f),
                    "假名 ${pct(kanaR)} 汉字 ${pct(hanR)}")
            hangulR > 0.10f ->
                Score(Lang.KOREAN, (hangulR * 2f).coerceAtMost(1f),
                    "谚文 ${pct(hangulR)}")
            hanR > 0.40f ->
                Score(Lang.CHINESE, (hanR * 1.5f).coerceAtMost(1f),
                    "汉字 ${pct(hanR)} 假名 ${pct(kanaR)}")
            latinR > 0.50f ->
                Score(Lang.LATIN, latinR, "拉丁 ${pct(latinR)}")
            else ->
                Score(Lang.LATIN, 0.3f, "无法判别，回落拉丁")
        }
    }

    /**
     * 对整本漫画多页抽样，投票得出全书语种。
     * 单页可能误判（比如整页只有一个"是"字会被判中文），多页投票才稳。
     */
    fun detectBook(samples: List<String>): Lang {
        if (samples.isEmpty()) return Lang.LATIN
        val votes = mutableMapOf<Lang, Int>()
        for (s in samples) {
            if (s.isBlank()) continue
            val r = detect(s)
            votes[r.lang] = (votes[r.lang] ?: 0) + 1
        }
        return votes.maxByOrNull { it.value }?.key ?: Lang.LATIN
    }

    private fun pct(v: Float) = "${(v * 100).toInt()}%"
}
