package com.mangavision.pro.util

import android.content.Context
import android.content.SharedPreferences
import com.mangavision.pro.engine.ApiAccount
import com.mangavision.pro.engine.AdvancedConfig
import com.mangavision.pro.engine.EngineCatalog
import com.mangavision.pro.engine.LlmProviders
import com.mangavision.pro.engine.RotationPolicy

/** 全部持久化配置 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("mvp_prefs", Context.MODE_PRIVATE)

    // ---------- 大模型 ----------

    /** 选中的提供商 id */
    var providerId: String
        get() = sp.getString("llm_provider_id", "deepseek") ?: "deepseek"
        set(v) = sp.edit().putString("llm_provider_id", v).apply()

    val llmProvider: LlmProviders.Provider
        get() = LlmProviders.byId(providerId)

    // ---------- 多 API 账户 ----------

    /**
     * 账户列表。
     *
     * 首次使用时，用旧的单账户字段初始化一个，保证平滑升级。
     */
    fun accounts(): List<ApiAccount> {
        val raw = sp.getString("llm_accounts", "") ?: ""
        val list = ApiAccount.listFromJson(raw)
        if (list.isNotEmpty()) return list

        // ⚠️ 迁移旧配置：必须直接读 SharedPreferences。
        // 绝不能调用 llmUrl / llmKey / llmModel 这些 getter —— 它们内部会再调 accounts()，
        // 造成无限递归直接 StackOverflowError 闪退（v4.4.0 事故）。
        val legacyUrl = sp.getString("llm_url", "") ?: ""
        val legacyKey = sp.getString("llm_key", "") ?: ""
        val legacyModel = sp.getString("llm_model", "") ?: ""
        val legacyProviderId = sp.getString("llm_provider_id", "deepseek") ?: "deepseek"

        if (legacyUrl.isNotBlank() && legacyKey.isNotBlank()) {
            val acc = ApiAccount(
                id = "migrated_1",
                providerId = legacyProviderId,
                name = LlmProviders.byId(legacyProviderId).name,
                endpoint = legacyUrl,
                apiKey = legacyKey,
                model = legacyModel.ifBlank { "deepseek-chat" }
            )
            saveAccounts(listOf(acc))
            return listOf(acc)
        }
        return emptyList()
    }

    fun saveAccounts(list: List<ApiAccount>) {
        sp.edit().putString("llm_accounts", ApiAccount.listToJson(list)).apply()
    }

    // ---------- 自定义服务商 ----------

    /** 用户自定义的服务商（可增删） */
    fun customProviders(): List<LlmProviders.Provider> {
        val raw = sp.getString("custom_providers", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.let { o -> LlmProviders.Provider.fromJson(o) }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveCustomProviders(list: List<LlmProviders.Provider>) {
        // 用 Collection 构造器，避开 JSONArray.put 单参数重载在 Kotlin 下的歧义
        val arr = org.json.JSONArray(list.map { it.toJson() })
        sp.edit().putString("custom_providers", arr.toString()).apply()
    }

    /** 全部服务商 = 内置 + 自定义 */
    fun allProviders(): List<LlmProviders.Provider> =
        LlmProviders.all + customProviders()

    

    /** 轮询策略 */
    var rotationPolicyId: String
        get() = sp.getString("rotation_policy", RotationPolicy.ROUND_ROBIN.id)
            ?: RotationPolicy.ROUND_ROBIN.id
        set(v) = sp.edit().putString("rotation_policy", v).apply()

    val rotationPolicy: RotationPolicy
        get() = RotationPolicy.byId(rotationPolicyId)

        /** 第一个启用的账户（供探测/测试用） */
    fun primaryAccount(): ApiAccount? = accounts().firstOrNull { it.enabled }

    /** 自建中转服务地址（可选） */
    var relayUrl: String
        get() = sp.getString("relay_url", "") ?: ""
        set(v) = sp.edit().putString("relay_url", v).apply()

    // ---------- 翻译引擎选择 ----------

    var translateProviderId: String
        get() = sp.getString("translate_provider", "auto") ?: "auto"
        set(v) = sp.edit().putString("translate_provider", v).apply()

    val translateProvider: EngineCatalog.TranslateProvider
        get() = EngineCatalog.TranslateProvider.byId(translateProviderId)

    // ---------- OCR 引擎 ----------

    var ocrProviderId: String
        get() = sp.getString("ocr_provider", "auto") ?: "auto"
        set(v) = sp.edit().putString("ocr_provider", v).apply()

    val ocrProvider: EngineCatalog.OcrProvider
        get() = EngineCatalog.OcrProvider.byId(ocrProviderId)

    var ocrSpaceKey: String
        get() = sp.getString("ocrspace_key", "") ?: ""
        set(v) = sp.edit().putString("ocrspace_key", v).apply()

    // ---------- 高级参数 ----------

    /**
     * 读取全部高级参数。
     * 每项单独存储，便于设置页逐项编辑。
     */
    fun advanced(): AdvancedConfig {
        val d = AdvancedConfig.DEFAULT
        return AdvancedConfig(
            wholePageRetries = sp.getInt("adv_whole_retries", d.wholePageRetries),
            chunkRetries = sp.getInt("adv_chunk_retries", d.chunkRetries),
            singleRetries = sp.getInt("adv_single_retries", d.singleRetries),
            chunkSize = sp.getInt("adv_chunk_size", d.chunkSize),
            concurrency = sp.getInt("adv_concurrency", d.concurrency),
            connectTimeoutSec = sp.getInt("adv_connect_timeout", d.connectTimeoutSec),
            readTimeoutSec = sp.getInt("adv_read_timeout", d.readTimeoutSec),
            callTimeoutSec = sp.getInt("adv_call_timeout", d.callTimeoutSec),
            temperature = sp.getFloat("adv_temperature", d.temperature.toFloat()).toDouble(),
            tokensPerBlock = sp.getInt("adv_tokens_per_block", d.tokensPerBlock),
            maxTokensCeiling = sp.getInt("adv_max_tokens", d.maxTokensCeiling),
            budgetPerBlockMs = sp.getLong("adv_budget_per_block", d.budgetPerBlockMs),
            budgetMinMs = sp.getLong("adv_budget_min", d.budgetMinMs),
            budgetMaxMs = sp.getLong("adv_budget_max", d.budgetMaxMs),
            wholePageAcceptRatio = sp.getFloat(
                "adv_accept_ratio", d.wholePageAcceptRatio.toFloat()
            ).toDouble(),
            allowCleartextHttp = sp.getBoolean("adv_allow_cleartext", d.allowCleartextHttp),
            translateSfx = sp.getBoolean("adv_translate_sfx", d.translateSfx),
            preferWholePage = sp.getBoolean("adv_prefer_whole", d.preferWholePage),
            backoffOnRateLimit = sp.getBoolean("adv_backoff", d.backoffOnRateLimit),
            backoffAttempts = sp.getInt("adv_backoff_attempts", d.backoffAttempts),
            autoRetryRounds = sp.getInt("adv_auto_retry_rounds", d.autoRetryRounds),
            maxShortSide = sp.getInt("adv_max_short_side", d.maxShortSide),
            minRenderTextSize = sp.getInt("adv_min_render_text_size", d.minRenderTextSize),
            bgExpandWithText = sp.getBoolean("adv_bg_expand", d.bgExpandWithText),
            minFontSize = sp.getFloat("adv_min_font", d.minFontSize),
            maxFontSize = sp.getFloat("adv_max_font", d.maxFontSize),
            textPadding = sp.getFloat("adv_padding", d.textPadding),
            verticalOutput = sp.getBoolean("vertical_output", d.verticalOutput)
        ).sanitized()
    }

    /** 保存全部高级参数 */
    fun saveAdvanced(c: AdvancedConfig) {
        val s = c.sanitized()
        sp.edit()
            .putInt("adv_whole_retries", s.wholePageRetries)
            .putInt("adv_chunk_retries", s.chunkRetries)
            .putInt("adv_single_retries", s.singleRetries)
            .putInt("adv_chunk_size", s.chunkSize)
            .putInt("adv_concurrency", s.concurrency)
            .putInt("adv_connect_timeout", s.connectTimeoutSec)
            .putInt("adv_read_timeout", s.readTimeoutSec)
            .putInt("adv_call_timeout", s.callTimeoutSec)
            .putFloat("adv_temperature", s.temperature.toFloat())
            .putInt("adv_tokens_per_block", s.tokensPerBlock)
            .putInt("adv_max_tokens", s.maxTokensCeiling)
            .putLong("adv_budget_per_block", s.budgetPerBlockMs)
            .putLong("adv_budget_min", s.budgetMinMs)
            .putLong("adv_budget_max", s.budgetMaxMs)
            .putFloat("adv_accept_ratio", s.wholePageAcceptRatio.toFloat())
            .putBoolean("adv_allow_cleartext", s.allowCleartextHttp)
            .putBoolean("adv_translate_sfx", s.translateSfx)
            .putBoolean("adv_prefer_whole", s.preferWholePage)
            .putBoolean("adv_backoff", s.backoffOnRateLimit)
            .putInt("adv_backoff_attempts", s.backoffAttempts)
            .putInt("adv_auto_retry_rounds", s.autoRetryRounds)
            .putInt("adv_max_short_side", s.maxShortSide)
            .putInt("adv_min_render_text_size", s.minRenderTextSize)
            .putBoolean("adv_bg_expand", s.bgExpandWithText)
            .putFloat("adv_min_font", s.minFontSize)
            .putFloat("adv_max_font", s.maxFontSize)
            .putFloat("adv_padding", s.textPadding)
            .putBoolean("vertical_output", s.verticalOutput)
            .apply()
    }

    // ---------- 兼容旧接口 ----------

    /** 竖排输出开关（映射到高级参数） */
    var verticalOutput: Boolean
        get() = sp.getBoolean("vertical_output", false)
        set(v) = sp.edit().putBoolean("vertical_output", v).apply()

    /** 是否翻译拟声词 */
    var translateSfx: Boolean
        get() = sp.getBoolean("adv_translate_sfx", false)
        set(v) = sp.edit().putBoolean("adv_translate_sfx", v).apply()

    // ---------- 输出目录 ----------

    var lastOutputUri: String
        get() = sp.getString("last_output_uri", "") ?: ""
        set(v) = sp.edit().putString("last_output_uri", v).apply()

    var lastOutputName: String
        get() = sp.getString("last_output_name", "") ?: ""
        set(v) = sp.edit().putString("last_output_name", v).apply()
}
