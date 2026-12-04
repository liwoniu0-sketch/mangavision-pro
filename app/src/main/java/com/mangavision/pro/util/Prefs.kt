package com.mangavision.pro.util

import android.content.Context
import android.content.SharedPreferences

/** 轻量配置存储（替代 DataStore，减少依赖） */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("mvp_prefs", Context.MODE_PRIVATE)

    var llmUrl: String
        get() = sp.getString("llm_url", "") ?: ""
        set(v) = sp.edit().putString("llm_url", v).apply()

    var llmKey: String
        get() = sp.getString("llm_key", "") ?: ""
        set(v) = sp.edit().putString("llm_key", v).apply()

    var llmModel: String
        get() = sp.getString("llm_model", "deepseek-chat") ?: "deepseek-chat"
        set(v) = sp.edit().putString("llm_model", v).apply()

    /** 竖排输出开关 */
    var verticalOutput: Boolean
        get() = sp.getBoolean("vertical_output", false)
        set(v) = sp.edit().putBoolean("vertical_output", v).apply()
}
