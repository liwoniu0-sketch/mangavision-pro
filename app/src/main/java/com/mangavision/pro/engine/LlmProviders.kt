package com.mangavision.pro.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * 大模型提供商预设库。
 *
 * 目标：用户选一个提供商 → 自动填好接口地址与默认模型名，
 * 只需要再粘贴自己的 API Key。
 *
 * 全部按 **OpenAI 兼容协议**（/v1/chat/completions）适配，
 * 这是当前业界事实标准，Claude/Gemini 也都有官方兼容端点。
 */
object LlmProviders {

    data class Provider(
        /** 唯一标识 */
        val id: String,
        /** 显示名 */
        val name: String,
        /** 完整接口地址（含 /chat/completions） */
        val endpoint: String,
        /** 推荐模型（逗号分隔的候选，第一个为默认） */
        val models: List<String>,
        /** 是否需要 API Key（本地 Ollama 不需要） */
        val needsKey: Boolean = true,
        /** 一句话说明 */
        val note: String = "",
        /** 是否用户自定义（可删除） */
        val custom: Boolean = false
    ) {
        val defaultModel: String get() = models.firstOrNull() ?: ""

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("endpoint", endpoint)
            put("models", JSONArray().apply { models.forEach { put(it) } })
            put("needsKey", needsKey)
            put("note", note)
        }

        companion object {
            fun fromJson(o: JSONObject): Provider {
                val arr = o.optJSONArray("models")
                val models = if (arr == null) emptyList()
                else (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
                return Provider(
                    id = o.optString("id", "custom"),
                    name = o.optString("name", "自定义"),
                    endpoint = o.optString("endpoint", ""),
                    models = models,
                    needsKey = o.optBoolean("needsKey", true),
                    note = o.optString("note", "用户自定义，兼容 OpenAI"),
                    custom = true
                )
            }
        }
    }

    /**
     * 全部预设。
     *
     * 顺序按「国内可用性 + 性价比」排列，国内可直连的放前面。
     */
    val all: List<Provider> = listOf(
        // ========== 国内可直连 ==========
        Provider(
            id = "deepseek",
            name = "DeepSeek 官方",
            endpoint = "https://api.deepseek.com/v1/chat/completions",
            models = listOf("deepseek-chat", "deepseek-reasoner"),
            note = "国内直连，价格极低，漫画翻译效果好"
        ),
        Provider(
            id = "siliconflow",
            name = "硅基流动 SiliconFlow",
            endpoint = "https://api.siliconflow.cn/v1/chat/completions",
            models = listOf(
                "deepseek-ai/DeepSeek-V3",
                "Qwen/Qwen2.5-72B-Instruct",
                "Qwen/Qwen2.5-7B-Instruct"
            ),
            note = "国内直连，聚合多模型，有免费额度"
        ),
        Provider(
            id = "qwen",
            name = "阿里通义千问",
            endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            models = listOf("qwen-plus", "qwen-max", "qwen-turbo"),
            note = "阿里云，国内直连，中文能力强"
        ),
        Provider(
            id = "moonshot",
            name = "月之暗面 Kimi",
            endpoint = "https://api.moonshot.cn/v1/chat/completions",
            models = listOf("moonshot-v1-8k", "moonshot-v1-32k", "kimi-k2-0711-preview"),
            note = "国内直连，长文本理解好"
        ),
        Provider(
            id = "zhipu",
            name = "智谱 GLM",
            endpoint = "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            models = listOf("glm-4-plus", "glm-4-flash", "glm-4-air"),
            note = "国内直连，glm-4-flash 有免费额度"
        ),
        Provider(
            id = "doubao",
            name = "字节豆包 Doubao",
            endpoint = "https://ark.cn-beijing.volces.com/api/v3/chat/completions",
            models = listOf("doubao-pro-32k", "doubao-lite-32k"),
            note = "火山方舟，需填接入点 ID 作为模型名"
        ),
        Provider(
            id = "baichuan",
            name = "百川智能",
            endpoint = "https://api.baichuan-ai.com/v1/chat/completions",
            models = listOf("Baichuan4", "Baichuan3-Turbo"),
            note = "国内直连"
        ),
        Provider(
            id = "minimax",
            name = "MiniMax",
            endpoint = "https://api.minimax.chat/v1/text/chatcompletion_v2",
            models = listOf("abab6.5s-chat", "abab6.5-chat"),
            note = "国内直连"
        ),

        // ========== 需代理/海外 ==========
        Provider(
            id = "openai",
            name = "OpenAI",
            endpoint = "https://api.openai.com/v1/chat/completions",
            models = listOf("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini", "o3-mini"),
            note = "需海外网络，质量最稳"
        ),
        Provider(
            id = "anthropic",
            name = "Anthropic Claude",
            endpoint = "https://api.anthropic.com/v1/chat/completions",
            models = listOf(
                "claude-3-5-sonnet-20241022",
                "claude-3-5-haiku-20241022"
            ),
            note = "Anthropic 官方 OpenAI 兼容端点；也可用第三方中转"
        ),
        Provider(
            id = "gemini",
            name = "Google Gemini",
            endpoint = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            models = listOf("gemini-2.0-flash", "gemini-2.5-flash", "gemini-1.5-flash"),
            note = "Google 官方 OpenAI 兼容端点，有免费额度"
        ),
        Provider(
            id = "xai",
            name = "xAI Grok",
            endpoint = "https://api.x.ai/v1/chat/completions",
            models = listOf("grok-2-latest", "grok-beta"),
            note = "需海外网络"
        ),
        Provider(
            id = "mistral",
            name = "Mistral AI",
            endpoint = "https://api.mistral.ai/v1/chat/completions",
            models = listOf("mistral-large-latest", "mistral-small-latest"),
            note = "欧洲厂商，有免费额度"
        ),
        Provider(
            id = "groq",
            name = "Groq（超高速）",
            endpoint = "https://api.groq.com/openai/v1/chat/completions",
            models = listOf(
                "llama-3.3-70b-versatile",
                "llama-3.1-8b-instant",
                "mixtral-8x7b-32768"
            ),
            note = "推理速度极快，有免费额度，适合高并发"
        ),
        Provider(
            id = "openrouter",
            name = "OpenRouter（聚合）",
            endpoint = "https://openrouter.ai/api/v1/chat/completions",
            models = listOf(
                "deepseek/deepseek-chat",
                "anthropic/claude-3.5-sonnet",
                "openai/gpt-4o-mini",
                "google/gemini-flash-1.5"
            ),
            note = "一个 Key 用遍所有模型，含免费模型"
        ),
        Provider(
            id = "together",
            name = "Together AI",
            endpoint = "https://api.together.xyz/v1/chat/completions",
            models = listOf(
                "meta-llama/Llama-3.3-70B-Instruct-Turbo",
                "Qwen/Qwen2.5-72B-Instruct-Turbo"
            ),
            note = "开源模型托管，有免费额度"
        ),
        Provider(
            id = "fireworks",
            name = "Fireworks AI",
            endpoint = "https://api.fireworks.ai/inference/v1/chat/completions",
            models = listOf(
                "accounts/fireworks/models/llama-v3p3-70b-instruct",
                "accounts/fireworks/models/qwen2p5-72b-instruct"
            ),
            note = "高速推理"
        ),
        Provider(
            id = "deepinfra",
            name = "DeepInfra",
            endpoint = "https://api.deepinfra.com/v1/openai/chat/completions",
            models = listOf(
                "meta-llama/Llama-3.3-70B-Instruct",
                "Qwen/Qwen2.5-72B-Instruct"
            ),
            note = "便宜的开源模型托管"
        ),
        Provider(
            id = "perplexity",
            name = "Perplexity",
            endpoint = "https://api.perplexity.ai/chat/completions",
            models = listOf("sonar", "sonar-pro"),
            note = "带联网搜索，翻译场景不必要"
        ),

        // ========== 本地 / 自建 ==========
        Provider(
            id = "ollama",
            name = "Ollama 本地",
            endpoint = "http://127.0.0.1:11434/v1/chat/completions",
            models = listOf("qwen2.5:7b", "llama3.2:3b", "gemma2:9b"),
            needsKey = false,
            note = "完全离线，需手机能访问到的 Ollama 服务"
        ),
        Provider(
            id = "lmstudio",
            name = "LM Studio 本地",
            endpoint = "http://127.0.0.1:1234/v1/chat/completions",
            models = listOf("local-model"),
            needsKey = false,
            note = "本地推理服务"
        ),
        Provider(
            id = "custom",
            name = "自定义 / 第三方中转",
            endpoint = "",
            models = listOf("deepseek-chat"),
            note = "手动填写任意 OpenAI 兼容地址"
        )
    )

    fun byId(id: String): Provider = all.firstOrNull { it.id == id } ?: all.last()

    /** 根据 endpoint 反查提供商（用于回填） */
    fun byEndpoint(endpoint: String): Provider? =
        all.firstOrNull { it.endpoint.isNotBlank() && it.endpoint == endpoint }
}
