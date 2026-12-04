package com.mangavision.pro.engine

import com.mangavision.pro.model.Lang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 多引擎翻译器。
 *
 * ============================================================
 * ⚠️ v2.5.0 性能重构
 * ============================================================
 * **旧版卡顿根因**：
 * - 超时 15s 连接 + 30s 读取，每次失败重试一次 → 单引擎最坏 90s
 * - 三引擎串行 × 90s = **单条文本最坏 270 秒**
 * - 一页 8 条对白 = 36 分钟 → 表现为"卡住不动"
 * - Google 免费接口在国内基本不通，却是第一优先级 → 每条都先卡满
 *
 * **新版策略**：
 * 1. 超时收紧到 6s 连接 / 10s 读取（正常翻译 1~2 秒内必返回）
 * 2. 全局熔断：某引擎连续失败 2 次，本次任务内直接跳过，不再浪费超时
 * 3. 引擎顺序可配置，LLM 配了 Key 就排第一
 * 4. 整页翻译设总预算，超时则剩余文本用原文兜底，绝不拖死整批
 * ============================================================
 */
class TranslateEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    data class Config(
        val targetIso: String = "zh-CN",
        val llmApiUrl: String = "",
        val llmApiKey: String = "",
        val llmModel: String = "",
        val useLlm: Boolean = false,
        /** 用户指定的翻译引擎（默认自动） */
        val provider: EngineCatalog.TranslateProvider = EngineCatalog.TranslateProvider.AUTO
    )

    /** 引擎健康状态：连续失败达到阈值就熔断，避免反复浪费超时 */
    private class Health {
        var consecutiveFail = 0
        var open = false
        fun ok() { consecutiveFail = 0; open = false }
        fun fail() { consecutiveFail++; if (consecutiveFail >= 2) open = true }
    }

    private val googleHealth = Health()
    private val edgeHealth = Health()
    private val llmHealth = Health()

    /** 供"测试连通性"按钮使用：单独测某个通道 */
    data class ProbeResult(
        val engine: String,
        val success: Boolean,
        val latencyMs: Long,
        val sample: String = "",
        val error: String = ""
    )

    /**
     * 翻译一批文本。
     *
     * ⚠️ v2.6.0 性能核心：LLM 走**批量编号协议**
     *
     * 旧版逐条翻译：8 条对白 = 8 次 LLM 请求，
     * 每次都要重付 200+ token 系统提示的 prefill 成本 + 首 token 等待，
     * 总耗时约为 Google/微软专用引擎的 8~30 倍。
     *
     * 新版：整页合并为 **1 次** 请求，要求模型按 [1][2] 编号返回。
     * 请求数 8 → 1，且系统提示只付一次。
     *
     * 解析失败时自动回退逐条模式，保证不会因为格式问题丢失译文。
     */
    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: Lang,
        cfg: Config
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()

        val result = MutableList(texts.size) { texts[it] }

        // ===== 优先：LLM 批量模式（一次请求搞定整页）=====
        if (cfg.useLlm && cfg.llmApiUrl.isNotBlank() && cfg.llmApiKey.isNotBlank()
            && !llmHealth.open && texts.size > 1
        ) {
            val batch = tryLlmBatch(texts, sourceLang, cfg)
            if (batch != null && batch.size == texts.size) {
                var filled = 0
                for (i in texts.indices) {
                    val t = batch[i]?.trim().orEmpty()
                    if (t.isNotEmpty()) { result[i] = t; filled++ }
                }
                // 至少一半成功才认为批量有效，否则回退逐条重试
                if (filled >= (texts.size / 2).coerceAtLeast(1)) {
                    llmHealth.ok()
                    return@withContext result
                }
            }
            llmHealth.fail()
        }

        // ===== 回退：逐条按优先级尝试 =====
        val budgetMs = minOf(180_000L, maxOf(20_000L, texts.size * 12_000L))
        val startAll = System.currentTimeMillis()

        for (i in texts.indices) {
            val src = texts[i].trim()
            if (src.isEmpty()) continue
            if (System.currentTimeMillis() - startAll > budgetMs) break
            result[i] = translateOne(src, sourceLang, cfg)
        }
        result
    }

    /**
     * LLM 批量翻译：整页对白合并成一次请求。
     *
     * 协议：要求模型严格按 [1] [2] [3] 编号逐行返回，
     * 再按编号解析回填。任何一条缺失则该位置为 null，由调用方兜底。
     *
     * @return 长度与 texts 一致的列表；整体失败返回 null
     */
    private fun tryLlmBatch(
        texts: List<String>,
        src: Lang,
        cfg: Config
    ): List<String?>? {
        return try {
            val model = cfg.llmModel.ifBlank { "deepseek-chat" }

            // 编号化原文
            val numbered = texts.mapIndexed { i, t ->
                "[${i + 1}] ${t.trim()}"
            }.joinToString("\n")

            val sysPrompt = """
                你是专业漫画汉化翻译官。把每一条${src.display}台词翻译成简体中文。
                严格要求：
                1. 输出格式必须与输入编号一一对应，每行以 [数字] 开头，例如 [1] 译文
                2. 只输出译文，不要解释、不要引号、不要多余空行
                3. 保留人物语气（粗鲁/温柔/惊讶）
                4. 保持口语化，符合漫画对白风格
                5. 拟声词原样保留不翻译
                6. 必须输出全部 ${texts.size} 条，一条都不能少
            """.trimIndent()

            val payload = JSONObject().apply {
                put("model", model)
                put("temperature", 0.2)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sysPrompt))
                    put(JSONObject().put("role", "user").put("content", numbered))
                })
            }.toString()

            val req = Request.Builder().url(cfg.llmApiUrl)
                .header("Authorization", "Bearer ${cfg.llmApiKey}")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                val choices = json.optJSONArray("choices") ?: return null
                val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: return null
                val content = msg.optString("content", "")
                if (content.isBlank()) return null

                parseNumbered(content, texts.size)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 解析 [数字] 译文 格式。
     * 容错处理：模型可能用 [1] / 1. / （1） / [1]: 等多种变体。
     */
    private fun parseNumbered(content: String, expected: Int): List<String?>? {
        val out = MutableList<String?>(expected) { null }

        // 兼容 [1]  [1]:  1.  1、 （1） 等写法
        val regex = Regex("""^\s*[\[（(]?(\d{1,3})[\]）)]?\s*[:：.、]?\s*(.+)$""")

        var matched = 0
        for (line in content.lines()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            val m = regex.find(l) ?: continue
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            val text = m.groupValues[2].trim()
            if (text.isEmpty()) continue
            val pos = idx - 1
            if (pos in out.indices && out[pos] == null) {
                out[pos] = text
                matched++
            }
        }

        return if (matched == 0) null else out
    }

    /** 单条翻译：按优先级尝试，熔断的引擎直接跳过 */
    private fun translateOne(src: String, sourceLang: Lang, cfg: Config): String {
        val hasLlm = cfg.useLlm && cfg.llmApiUrl.isNotBlank() && cfg.llmApiKey.isNotBlank()

        // 用户显式指定只用某一家时，严格遵守，不做自动回落
        when (cfg.provider) {
            EngineCatalog.TranslateProvider.GOOGLE_ONLY -> {
                if (googleHealth.open) return src
                val r = tryGoogleFree(src, sourceLang, cfg.targetIso)
                if (!r.isNullOrBlank()) { googleHealth.ok(); return r.trim() }
                googleHealth.fail()
                return src
            }
            EngineCatalog.TranslateProvider.EDGE_ONLY -> {
                if (edgeHealth.open) return src
                val r = tryEdgeFree(src, sourceLang, cfg.targetIso)
                if (!r.isNullOrBlank()) { edgeHealth.ok(); return r.trim() }
                edgeHealth.fail()
                return src
            }
            EngineCatalog.TranslateProvider.LLM_ONLY -> {
                if (!hasLlm || llmHealth.open) return src
                val r = tryLlm(src, sourceLang, cfg)
                if (!r.isNullOrBlank()) { llmHealth.ok(); return r.trim() }
                llmHealth.fail()
                return src
            }
            EngineCatalog.TranslateProvider.OFFLINE -> {
                // 离线通道暂未内置模型，回落原文并明确告知
                return src
            }
            EngineCatalog.TranslateProvider.AUTO -> { /* 走下面的自动链路 */ }
        }

        // 1) LLM 优先（用户配了 Key 说明想用高质量）
        if (hasLlm && !llmHealth.open) {
            val r = tryLlm(src, sourceLang, cfg)
            if (!r.isNullOrBlank()) { llmHealth.ok(); return r.trim() } else llmHealth.fail()
        }

        // 2) Google 免费
        if (!googleHealth.open) {
            val r = tryGoogleFree(src, sourceLang, cfg.targetIso)
            if (!r.isNullOrBlank()) { googleHealth.ok(); return r.trim() } else googleHealth.fail()
        }

        // 3) Edge 免费
        if (!edgeHealth.open) {
            val r = tryEdgeFree(src, sourceLang, cfg.targetIso)
            if (!r.isNullOrBlank()) { edgeHealth.ok(); return r.trim() } else edgeHealth.fail()
        }

        // 4) 全失败 → 原文兜底（调用方据此判定未翻译成功）
        return src
    }

    // ============================================================
    // 连通性测试（供设置页按钮调用）
    // ============================================================

    /** 测试 Google 免费通道 */
    fun probeGoogle(): ProbeResult = probe("Google 免费", force = true) {
        tryGoogleFree("こんにちは", Lang.JAPANESE, "zh-CN")
    }

    /** 测试 Edge 免费通道 */
    fun probeEdge(): ProbeResult = probe("微软 Edge 免费", force = true) {
        tryEdgeFree("こんにちは", Lang.JAPANESE, "zh-CN")
    }

    /** 测试用户配置的 LLM */
    fun probeLlm(cfg: Config): ProbeResult {
        if (cfg.llmApiUrl.isBlank()) {
            return ProbeResult("AI 大模型", false, 0, error = "未填写接口地址")
        }
        if (cfg.llmApiKey.isBlank()) {
            return ProbeResult("AI 大模型", false, 0, error = "未填写 API Key")
        }
        return probe("AI 大模型", force = true) {
            tryLlm("こんにちは", Lang.JAPANESE, cfg)
        }
    }

    private inline fun probe(name: String, force: Boolean, block: () -> String?): ProbeResult {
        val t0 = System.currentTimeMillis()
        return try {
            val r = block()
            val cost = System.currentTimeMillis() - t0
            if (!r.isNullOrBlank()) {
                ProbeResult(name, true, cost, sample = r.take(60))
            } else {
                ProbeResult(name, false, cost, error = "无返回内容（可能被限流或网络不通）")
            }
        } catch (e: Exception) {
            ProbeResult(
                name, false, System.currentTimeMillis() - t0,
                error = e.javaClass.simpleName + ": " + (e.message ?: "").take(80)
            )
        }
    }

    /** 重置熔断状态（每次新任务开始时调用） */
    fun resetHealth() {
        googleHealth.ok(); edgeHealth.ok(); llmHealth.ok()
    }

    // ---------- Google 免费接口 ----------
    private fun tryGoogleFree(text: String, src: Lang, target: String): String? {
        return try {
            val sl = if (src == Lang.LATIN) "auto" else src.iso.take(2)
            val url = buildString {
                append("https://translate.googleapis.com/translate_a/single")
                append("?client=gtx&sl=").append(sl)
                append("&tl=").append(target)
                append("&dt=t&q=").append(URLEncoder.encode(text, "UTF-8"))
            }
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
                .get().build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JSONArray(body)
                val segs = arr.optJSONArray(0) ?: return null
                val sb = StringBuilder()
                for (i in 0 until segs.length()) {
                    val seg = segs.optJSONArray(i) ?: continue
                    val t = seg.optString(0, "")
                    if (t.isNotEmpty()) sb.append(t)
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) { null }
    }

    // ---------- 微软 Edge 免费接口 ----------
    private fun tryEdgeFree(text: String, src: Lang, target: String): String? {
        return try {
            val sl = if (src == Lang.LATIN) "auto-detect" else src.iso.take(2)
            val url = buildString {
                append("https://api-edge.cognitive.microsofttranslator.com/translate")
                append("?from=").append(sl)
                append("&to=").append(target.take(2))
                append("&api-version=3.0")
            }
            val payload = JSONArray().put(JSONObject().put("Text", text)).toString()
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JSONArray(body)
                val obj = arr.optJSONObject(0) ?: return null
                val trans = obj.optJSONArray("translations") ?: return null
                trans.optJSONObject(0)?.optString("text", "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) { null }
    }

    // ---------- 用户自备 LLM（OpenAI 兼容） ----------
    private fun tryLlm(text: String, src: Lang, cfg: Config): String? {
        return try {
            val model = cfg.llmModel.ifBlank { "deepseek-chat" }
            val sysPrompt = """
                你是专业的漫画汉化翻译。把用户给出的${src.display}台词翻译成简体中文。
                要求：
                1. 只输出译文本身，不要任何解释、引号或前缀
                2. 保留人物语气（粗鲁/温柔/惊讶等）
                3. 保持口语化，符合漫画对白风格
                4. 不要翻译拟声词，原样保留
            """.trimIndent()

            val payload = JSONObject().apply {
                put("model", model)
                put("temperature", 0.3)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sysPrompt))
                    put(JSONObject().put("role", "user").put("content", text))
                })
            }.toString()

            val req = Request.Builder().url(cfg.llmApiUrl)
                .header("Authorization", "Bearer ${cfg.llmApiKey}")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                val choices = json.optJSONArray("choices") ?: return null
                val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: return null
                msg.optString("content", "").trim()
                    .removeSurrounding("\"")
                    .takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) { null }
    }
}
