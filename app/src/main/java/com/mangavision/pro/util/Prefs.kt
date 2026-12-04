package com.mangavision.pro.util

import android.content.Context
import android.content.SharedPreferences
import com.mangavision.pro.engine.EngineCatalog

/** 轻量配置存储 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("mvp_prefs", Context.MODE_PRIVATE)

    // ---------- 翻译引擎 ----------

    var llmUrl: String
        get() = sp.getString("llm_url", "") ?: ""
        set(v) = sp.edit().putString("llm_url", v).apply()

    var llmKey: String
        get() = sp.getString("llm_key", "") ?: ""
        set(v) = sp.edit().putString("llm_key", v).apply()

    var llmModel: String
        get() = sp.getString("llm_model", "deepseek-chat") ?: "deepseek-chat"
        set(v) = sp.edit().putString("llm_model", v).apply()

    /** 自建中转服务地址（可选） */
    var relayUrl: String
        get() = sp.getString("relay_url", "") ?: ""
        set(v) = sp.edit().putString("relay_url", v).apply()

    /** 用户选择的翻译引擎 */
    var translateProviderId: String
        get() = sp.getString("translate_provider", "auto") ?: "auto"
        set(v) = sp.edit().putString("translate_provider", v).apply()

    val translateProvider: EngineCatalog.TranslateProvider
        get() = EngineCatalog.TranslateProvider.byId(translateProviderId)

    // ---------- OCR 引擎 ----------

    /** 用户选择的 OCR 引擎 */
    var ocrProviderId: String
        get() = sp.getString("ocr_provider", "auto") ?: "auto"
        set(v) = sp.edit().putString("ocr_provider", v).apply()

    val ocrProvider: EngineCatalog.OcrProvider
        get() = EngineCatalog.OcrProvider.byId(ocrProviderId)

    /** OCR.space 用户自己的 Key（可选，为空则用内置测试 Key） */
    var ocrSpaceKey: String
        get() = sp.getString("ocrspace_key", "") ?: ""
        set(v) = sp.edit().putString("ocrspace_key", v).apply()

    // ---------- 外观 ----------

    /** 竖排输出开关 */
    var verticalOutput: Boolean
        get() = sp.getBoolean("vertical_output", false)
        set(v) = sp.edit().putBoolean("vertical_output", v).apply()

    /** 是否翻译拟声词（默认关，符合汉化组惯例） */
    var translateSfx: Boolean
        get() = sp.getBoolean("translate_sfx", false)
        set(v) = sp.edit().putBoolean("translate_sfx", v).apply()

    // ---------- 输出目录 ----------

    var lastOutputUri: String
        get() = sp.getString("last_output_uri", "") ?: ""
        set(v) = sp.edit().putString("last_output_uri", v).apply()

    var lastOutputName: String
        get() = sp.getString("last_output_name", "") ?: ""
        set(v) = sp.edit().putString("last_output_name", v).apply()
}
