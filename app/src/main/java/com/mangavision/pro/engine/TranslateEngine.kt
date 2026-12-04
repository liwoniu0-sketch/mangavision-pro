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
 * 多引擎翻译器（全部免费路线）。
 *
 * 引擎优先级（可配置）：
 * 1. Google 免费接口（无 Key，质量中上）
 * 2. 微软 Edge 免费接口（无 Key，容灾）
 * 3. 用户自备 LLM API（OpenAI 兼容，质量最优，需 Key）
 *
 * 关键设计：**任何引擎失败都必须回落原文，绝不返回空**。
 * 宁可让用户看到看不懂的原文，也不能让气泡变成空白。
 */
class TranslateEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class Config(
        val targetIso: String = "zh-CN",
        val llmApiUrl: String = "",
        val llmApiKey: String = "",
        val llmModel: String = "",
        /** 是否启用 LLM（有 Key 才有意义） */
        val useLlm: Boolean = false
    )

    /**
     * 翻译一批文本。
     *
     * 返回与入参一一对应的译文列表，长度必然相等。
     * 任何引擎全部失败时回落原文（绝不返回空串），
     * 调用方通过比对 translation != original 判断是否真正翻译成功。
     */
    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: Lang,
        cfg: Config
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()

        val result = MutableList(texts.size) { texts[it] }

        // 逐条翻译（漫画对白短，整批拼接会破坏语义边界）
        for (i in texts.indices) {
            val src = texts[i].trim()
            if (src.isEmpty()) continue

            var translated: String? = null

            // 1) LLM（质量最优）
            if (cfg.useLlm && cfg.llmApiUrl.isNotBlank() && cfg.llmApiKey.isNotBlank()) {
                translated = retryOnce { tryLlm(src, sourceLang, cfg) }
            }

            // 2) Google 免费接口
            if (translated.isNullOrBlank()) {
                translated = retryOnce { tryGoogleFree(src, sourceLang, cfg.targetIso) }
            }

            // 3) Edge 免费接口
            if (translated.isNullOrBlank()) {
                translated = retryOnce { tryEdgeFree(src, sourceLang, cfg.targetIso) }
            }

            // 4) 全部失败 → 保留原文（绝不返回空）
            val finalText = translated?.trim()?.takeIf { it.isNotBlank() } ?: src
            result[i] = finalText
        }
        result
    }

    /** 失败重试一次：网络抖动是最常见原因，重试能显著提升成功率 */
    private inline fun retryOnce(block: () -> String?): String? {
        val first = try { block() } catch (e: Exception) { null }
        if (!first.isNullOrBlank()) return first
        try { Thread.sleep(250) } catch (_: InterruptedException) {}
        return try { block() } catch (e: Exception) { null }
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
