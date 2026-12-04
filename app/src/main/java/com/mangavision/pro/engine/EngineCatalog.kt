package com.mangavision.pro.engine

import com.mangavision.pro.model.Lang

/**
 * 引擎选项定义（供设置页下拉选择）。
 *
 * 用户可自主指定：
 * - OCR 引擎（本地离线 / 免费在线）
 * - 翻译引擎（自动 / 指定某一家）
 */
object EngineCatalog {

    // ============================================================
    // OCR 引擎
    // ============================================================

    enum class OcrProvider(
        val id: String,
        val display: String,
        val desc: String,
        val offline: Boolean,
        val needsKey: Boolean = false
    ) {
        /** ML Kit 中文脚本：离线、免费、无限次，中文竖排最优 */
        MLKIT_CHINESE(
            "mlkit_zh", "ML Kit 中文（离线）",
            "零成本零延迟，中文/竖排最优，无需网络", offline = true
        ),

        /** ML Kit 日文脚本：日漫首选 */
        MLKIT_JAPANESE(
            "mlkit_ja", "ML Kit 日文（离线）",
            "专为日文漫画训练，识别假名与竖排最准", offline = true
        ),

        /** ML Kit 韩文脚本 */
        MLKIT_KOREAN(
            "mlkit_ko", "ML Kit 韩文（离线）",
            "韩漫条漫首选", offline = true
        ),

        /** ML Kit 拉丁脚本：英文漫画 */
        MLKIT_LATIN(
            "mlkit_en", "ML Kit 拉丁（离线）",
            "英文/欧洲漫画，速度最快", offline = true
        ),

        /** 自动：按页面内容自动判别语种并选脚本（推荐） */
        AUTO(
            "auto", "自动判别（推荐）",
            "按 Unicode 统计自动选择中文/日文/韩文/拉丁脚本", offline = true
        ),

        /** OCR.space 免费在线：多 Key 轮询 */
        OCRSPACE(
            "ocrspace", "OCR.space 免费在线（多Key轮询）",
            "云端识别，内置多个免费 Key 自动轮换；作为离线失败的兜底",
            offline = false
        ),

        /** OCR.space + ML Kit 双引擎交叉验证 */
        HYBRID(
            "hybrid", "混合模式（本地+云端）",
            "先 ML Kit 本地识别，结果太少时自动用 OCR.space 补漏；准确率最高但最慢",
            offline = false
        );

        companion object {
            fun byId(id: String): OcrProvider =
                entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    // ============================================================
    // 翻译引擎
    // ============================================================

    enum class TranslateProvider(
        val id: String,
        val display: String,
        val desc: String
    ) {
        /** 自动：LLM(若配置) → Google → Edge → 原文，带熔断 */
        AUTO(
            "auto", "自动选择（推荐）",
            "优先用你配置的 AI 大模型，失败自动切换免费通道"
        ),

        /** 只用 LLM */
        LLM_ONLY(
            "llm", "仅 AI 大模型",
            "质量最好，需配置接口地址与 Key；批量翻译，一次请求处理整页"
        ),

        /** 只用 Google 免费 */
        GOOGLE_ONLY(
            "google", "仅 Google 免费",
            "无需 Key，速度最快；国内可能不通"
        ),

        /** 只用 Edge 免费 */
        EDGE_ONLY(
            "edge", "仅微软 Edge 免费",
            "无需 Key，国内连通性通常好于 Google"
        ),

        /** 只用离线（预留：ML Kit Translate） */
        OFFLINE(
            "offline", "离线翻译（实验）",
            "完全不联网，质量一般，适合隐私敏感场景"
        );

        companion object {
            fun byId(id: String): TranslateProvider =
                entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    /** 把用户选的 OCR 引擎映射到具体脚本；AUTO 返回 null 走自动判别 */
    fun scriptFor(p: OcrProvider): String? = when (p) {
        OcrProvider.MLKIT_CHINESE -> "chinese"
        OcrProvider.MLKIT_JAPANESE -> "japanese"
        OcrProvider.MLKIT_KOREAN -> "korean"
        OcrProvider.MLKIT_LATIN -> "latin"
        OcrProvider.AUTO,
        OcrProvider.OCRSPACE,
        OcrProvider.HYBRID -> null
    }

    /** 把 OCR 引擎映射到预设语种（用于翻译源语言） */
    fun langFor(p: OcrProvider): Lang? = when (p) {
        OcrProvider.MLKIT_CHINESE -> Lang.CHINESE
        OcrProvider.MLKIT_JAPANESE -> Lang.JAPANESE
        OcrProvider.MLKIT_KOREAN -> Lang.KOREAN
        OcrProvider.MLKIT_LATIN -> Lang.LATIN
        else -> null
    }
}
