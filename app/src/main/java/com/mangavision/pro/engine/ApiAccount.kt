package com.mangavision.pro.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * 一个可用的 API 账户配置。
 *
 * 支持多个账户同时配置，翻译时按策略轮询使用，
 * 某个账户被限流(429)或失败时自动切到下一个。
 */
data class ApiAccount(
    /** 本地唯一 id（时间戳生成） */
    val id: String = "",
    /** 服务商 id（LlmProviders 里的 id，可为 custom） */
    val providerId: String = "custom",
    /** 显示名，默认用服务商名 + 序号 */
    val name: String = "",
    /** 完整接口地址 */
    val endpoint: String = "",
    /** API Key */
    val apiKey: String = "",
    /** 模型名（**任何服务商都可自定义**） */
    val model: String = "",
    /** 是否启用 */
    val enabled: Boolean = true
) {
    val isValid: Boolean
        get() = enabled && endpoint.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    /** 用于 UI 显示的简短标识 */
    val label: String
        get() = name.ifBlank {
            val p = LlmProviders.byId(providerId)
            "${p.name} · ${model.ifBlank { "未设模型" }}"
        }

    /** 规范化后的可用接口地址（自动补 /chat/completions 后缀） */
    val resolvedEndpoint: String get() = normalizeEndpoint(endpoint)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("providerId", providerId)
        put("name", name)
        put("endpoint", endpoint)
        put("apiKey", apiKey)
        put("model", model)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject): ApiAccount = ApiAccount(
            id = o.optString("id", ""),
            providerId = o.optString("providerId", "custom"),
            name = o.optString("name", ""),
            endpoint = o.optString("endpoint", ""),
            apiKey = o.optString("apiKey", ""),
            model = o.optString("model", ""),
            enabled = o.optBoolean("enabled", true)
        )

        /**
         * 接口地址智能补全。
         *
         * 第三方中转通常只给到 base url：
         *   输入 https://api.xxx.com           → https://api.xxx.com/v1/chat/completions
         *   输入 https://api.xxx.com/v1        → https://api.xxx.com/v1/chat/completions
         *   输入 https://api.xxx.com/v1/       → https://api.xxx.com/v1/chat/completions
         *   输入 .../chat/completions          → 原样不变
         *   输入 .../completions (非 chat)     → 原样不变（用户明确指定）
         */
        fun normalizeEndpoint(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return s

            // 去掉末尾多余斜杠
            while (s.endsWith("/")) s = s.dropLast(1)

            // 已包含 chat/completions，直接用
            if (s.contains("/chat/completions", ignoreCase = true)) return s

            // 结尾是 /completions 或 /messages，视为用户已指定完整路径
            if (s.endsWith("/completions", ignoreCase = true) ||
                s.endsWith("/messages", ignoreCase = true)
            ) return s

            // 以 /v1 结尾 → 补 /chat/completions
            if (Regex("""/v\d+(\.\d+)?$""").containsMatchIn(s)) {
                return "$s/chat/completions"
            }
            // 以 /v1beta 之类结尾（Gemini 风格）
            if (s.endsWith("/v1beta", ignoreCase = true) ||
                s.endsWith("/v1alpha", ignoreCase = true)
            ) {
                return "$s/openai/chat/completions"
            }
            // 否则补 /v1/chat/completions
            return "$s/v1/chat/completions"
        }

        fun listToJson(list: List<ApiAccount>): String {
            // 用 Collection 构造器，避开 JSONArray.put 单参数重载在 Kotlin 下的歧义
            return JSONArray(list.map { it.toJson() }).toString()
        }

        fun listFromJson(raw: String): List<ApiAccount> {
            if (raw.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull {
                    arr.optJSONObject(it)?.let { o -> fromJson(o) }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}

/**
 * 多账户调度策略。
 */
enum class RotationPolicy(val id: String, val display: String, val desc: String) {
    ROUND_ROBIN(
        "round_robin",
        "轮询",
        "每个请求依次换下一个账户，把负载摊平，最适合多 Key 抗限流"
    ),
    FAILOVER(
        "failover",
        "故障转移",
        "优先用第一个，失败或限流才换下一个，省额度"
    ),
    FASTEST(
        "fastest",
        "最快优先",
        "优先用最近响应最快的账户，适合各账户速度差异大的情况"
    );

    companion object {
        fun byId(id: String): RotationPolicy =
            entries.firstOrNull { it.id == id } ?: ROUND_ROBIN
    }
}
