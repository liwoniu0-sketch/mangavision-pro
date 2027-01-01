package com.mangavision.pro.engine

import com.mangavision.pro.model.Lang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
 * v3.0.0 性能大修（针对"同一张图慢 30 倍"）
 * ============================================================
 *
 * **三个真实根因（已逐个修复）**：
 *
 * 1. **拒答误判（最严重）**
 *    旧特征库含"抱歉/对不起/我无法/我不能"，
 *    但漫画里「ごめん」标准译文就是"对不起"，「できない」就是"我不能"。
 *    结果：正常译文被判为拒答 → 丢弃 → 换提示词重试 → 再丢 → 白跑两次请求。
 *    **修复**：只保留明确的机器话术特征，绝不含正常台词词汇。
 *
 * 2. **串行处理**
 *    23 个块逐个 await，每块 1~2 秒 = 30~50 秒。
 *    **修复**：并发 4 路，总耗时降到 1/4。
 *
 * 3. **超时过长 + 网络失败也重试**
 *    45 秒 readTimeout，失败还换提示词重试 → 最坏单块 90 秒。
 *    **修复**：超时降到 10 秒，网络失败立即换源不重试。
 *
 * 另外：批量协议要求编号对应，一次请求处理整页。
 * ============================================================
 */
class TranslateEngine {

    /**
     * OkHttpClient 按配置动态构建并缓存。
     *
     * ⚠️ 旧版是类级常量，导致超时参数写死、无法从设置页调整。
     * 现在按 (connect, read, call) 三元组缓存，配置变了自动重建。
     */
    @Volatile
    private var cachedClient: OkHttpClient? = null
    @Volatile
    private var cachedKey: String = ""

    private fun clientFor(adv: AdvancedConfig): OkHttpClient {
        val key = "${adv.connectTimeoutSec}/${adv.readTimeoutSec}/${adv.callTimeoutSec}/${adv.allowCleartextHttp}"
        cachedClient?.let { if (cachedKey == key) return it }
        val c = OkHttpClient.Builder()
            .connectTimeout(adv.connectTimeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(adv.readTimeoutSec.toLong(), TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(adv.callTimeoutSec.toLong(), TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                if (!adv.allowCleartextHttp && request.url.scheme.equals("http", ignoreCase = true)) {
                    throw java.io.IOException("已关闭「允许局域网明文 HTTP」：仅允许 https:// 请求")
                }
                chain.proceed(request)
            }
            .build()
        cachedClient = c
        cachedKey = key
        return c
    }

        /** 当前生效的配置（每次 translateBatch 开始时设置） */
    @Volatile
    private var currentAdv: AdvancedConfig = AdvancedConfig.DEFAULT
data class Config(
        val targetIso: String = "zh-CN",
        val llmApiUrl: String = "",
        val llmApiKey: String = "",
        val llmModel: String = "",
        val useLlm: Boolean = false,
        val provider: EngineCatalog.TranslateProvider = EngineCatalog.TranslateProvider.AUTO,
        val relayUrl: String = "",
        /** 是否翻译拟声词（默认关，符合汉化组惯例） */
        val translateSfx: Boolean = false,
        /** 全部可调参数 */
        val adv: AdvancedConfig = AdvancedConfig.DEFAULT,
        /** 多账户列表（为空时回退到 llmApiUrl/llmApiKey/llmModel） */
        val accounts: List<ApiAccount> = emptyList(),
        /** 多账户调度策略 */
        val rotation: RotationPolicy = RotationPolicy.ROUND_ROBIN
    ) {
        /** 实际参与轮询的账户列表 */
        fun effectiveAccounts(): List<ApiAccount> {
            val list = accounts.filter { it.isValid }
            if (list.isNotEmpty()) return list
            if (llmApiUrl.isNotBlank() && llmApiKey.isNotBlank() && llmModel.isNotBlank()) {
                return listOf(
                    ApiAccount(
                        id = "_legacy",
                        providerId = "custom",
                        name = "默认账户",
                        endpoint = llmApiUrl,
                        apiKey = llmApiKey,
                        model = llmModel
                    )
                )
            }
            return emptyList()
        }

        val hasLlmAccount: Boolean get() = useLlm && effectiveAccounts().isNotEmpty()
    }

    // ============================================================
    // 多账户轮询
    // ============================================================

    /** 轮询游标 */
    private val rotationCursor = java.util.concurrent.atomic.AtomicInteger(0)

    /** 每个账户最近一次成功耗时（毫秒），供「最快优先」排序 */
    private val accountLatency = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 每个账户连续失败次数，供「故障转移」排序 */
    private val accountFailCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * 按策略生成账户尝试顺序。
     */
    private fun orderAccounts(cfg: Config): List<ApiAccount> {
        val list = cfg.effectiveAccounts()
        if (list.size <= 1) return list

        return when (cfg.rotation) {
            RotationPolicy.ROUND_ROBIN -> {
                val start = (rotationCursor.getAndIncrement() and Int.MAX_VALUE) % list.size
                list.indices.map { list[(start + it) % list.size] }
            }
            RotationPolicy.FAILOVER -> list.sortedBy { accountFailCount[it.id] ?: 0 }
            RotationPolicy.FASTEST -> list.sortedBy { accountLatency[it.id] ?: -1L }
        }
    }

    /**
     * 用多账户执行请求：按策略顺序逐个尝试，成功即返回。
     */
    private fun <T> withAccounts(cfg: Config, block: (ApiAccount) -> T?): T? {
        val ordered = orderAccounts(cfg)
        if (ordered.isEmpty()) return null
        for (acc in ordered) {
            val t0 = System.currentTimeMillis()
            val r = try { block(acc) } catch (e: Exception) { null }
            if (r != null) {
                accountLatency[acc.id] = System.currentTimeMillis() - t0
                accountFailCount[acc.id] = 0
                return r
            }
            accountFailCount[acc.id] = (accountFailCount[acc.id] ?: 0) + 1
        }
        return null
    }

    private class Health {
        var consecutiveFail = 0
        var open = false
        fun ok() { consecutiveFail = 0; open = false }
        fun fail() { consecutiveFail++; if (consecutiveFail >= 5) open = true }
    }

    private val googleHealth = Health()
    private val edgeHealth = Health()
    private val llmHealth = Health()
    private val relayHealth = Health()

    data class ProbeResult(
        val engine: String,
        val success: Boolean,
        val latencyMs: Long,
        val sample: String = "",
        val error: String = ""
    )

    // ============================================================
    // 拟声词过滤 —— 这类内容不送去翻译
    // ============================================================

    /**
     * 判断是否为拟声词/音效/装饰性文字。
     *
     * 特征：
     * - 几乎全是片假名且很短（ドーン、ゴゴゴ、バキッ）
     * - 全符号
     * - 单字符
     */
    fun isSfxOrNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        // 单字符基本无意义
        if (t.length <= 1) return true

        // 纯符号/数字
        if (t.all { !it.isLetter() }) return true

        // 片假名占比 > 80% 且长度 <= 6 → 极可能是拟声词
        val katakana = t.count { it.code in 0x30A0..0x30FF || it == 'ー' }
        if (katakana >= t.length * 0.8 && t.length <= 6) return true

        // 重复字符（ゴゴゴゴ）
        if (t.length >= 3 && t.toSet().size <= 2) return true

        return false
    }

    // ============================================================
    // 拒答识别 —— 严格版，绝不误判正常台词
    // ============================================================

    /**
     * 判断模型是否"拒绝翻译"。
     *
     * ⚠️ v3.0 关键修复：
     * 旧版含"抱歉/对不起/我无法/我不能"，
     * 但这些都是**正常漫画台词的标准译法**，导致大量误判。
     *
     * 现在只保留**明确的 AI 机器话术**，这些在正常译文中不可能出现。
     */
    private fun isRefusal(text: String, originalLen: Int): Boolean {
        if (text.isBlank()) return true
        val t = text.trim()

        // 只匹配机器话术，不含任何正常台词词汇
        val hardRefusal = listOf(
            "作为一个AI", "作为AI", "作为人工智能",
            "我无法协助", "我无法提供", "我无法完成这个",
            "不能协助你", "无法帮助您", "我无法满足",
            "as an ai", "i'm an ai", "i cannot assist", "i can't help with",
            "i'm unable to assist", "i am unable to"
        )
        for (p in hardRefusal) {
            if (t.contains(p, ignoreCase = true)) return true
        }

        // 讲解式输出（明显在解释而非翻译）
        if (originalLen > 0 && t.length > originalLen * 5) {
            val explainMarks = listOf("是指", "指的是", "通常表示", "这个词", "这种表达", "意思是说")
            if (explainMarks.count { t.contains(it) } >= 2) return true
        }

        return false
    }

    // ============================================================
    // 提示词
    // ============================================================

    private fun promptBatch(src: Lang, count: Int): String = """
        将下列${src.display}漫画台词逐条翻译为简体中文。

        输出格式：严格按 [数字] 对应，例如 [1] 译文
        要求：
        1. 只输出译文，不要解释或评论
        2. 必须输出全部 $count 条
        3. 保留人物语气，不要弱化
    """.trimIndent()

    private fun promptSingle(src: Lang): String =
        "把下面的${src.display}文本翻译成简体中文，只输出译文："

    // ============================================================
    // 主入口
    // ============================================================

    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: Lang,
        cfg: Config
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()

        val adv = cfg.adv.sanitized()
        currentAdv = adv
        resetHealth()
        val tStart = System.currentTimeMillis()

        val result = MutableList(texts.size) { texts[it] }
        val hasLlm = cfg.hasLlmAccount

        val budgetMs = (texts.size * adv.budgetPerBlockMs)
            .coerceIn(adv.budgetMinMs, adv.budgetMaxMs)
        fun overBudget() = System.currentTimeMillis() - tStart > budgetMs

        if (hasLlm && texts.size > 1) {
            // ===== 阶段 1：整页一次，失败按配置重试 N 次 =====
            if (adv.preferWholePage) {
                var wholeDone = false
                var attempt = 0
                while (attempt <= adv.wholePageRetries && !wholeDone && !overBudget()) {
                    val whole = callLlmBatch(
                        texts, sourceLang, cfg, promptBatch(sourceLang, texts.size)
                    )
                    if (whole != null) {
                        var filled = 0
                        whole.forEachIndexed { i, t ->
                            val real = t?.trim().orEmpty()
                            if (real.isNotEmpty() && real != texts[i].trim()) {
                                result[i] = real
                                filled++
                            }
                        }
                        if (filled >= texts.size * adv.wholePageAcceptRatio) {
                            wholeDone = true
                            break
                        }
                    }
                    attempt++
                }
                if (wholeDone || result.indices.all { result[it] != texts[it].trim() }) {
                    return@withContext result
                }
            }

            // ===== 阶段 2：分片并发（每片可重试）=====
            if (!overBudget()) {
                val chunks = texts.indices.chunked(adv.chunkSize)
                val sem = Semaphore(adv.concurrency)
                coroutineScope {
                    chunks.map { idxs ->
                        async {
                            sem.withPermit {
                                if (overBudget()) return@withPermit
                                val subTexts = idxs.map { texts[it] }
                                var attempt = 0
                                var done = false
                                while (attempt <= adv.chunkRetries && !done && !overBudget()) {
                                    val batch = callLlmBatch(
                                        subTexts, sourceLang, cfg,
                                        promptBatch(sourceLang, subTexts.size)
                                    )
                                    if (batch != null) {
                                        var n = 0
                                        batch.forEachIndexed { k, t ->
                                            val real = t?.trim().orEmpty()
                                            if (real.isNotEmpty() && real != subTexts[k].trim()) {
                                                result[idxs[k]] = real
                                                n++
                                            }
                                        }
                                        if (n >= subTexts.size * adv.wholePageAcceptRatio) done = true
                                    }
                                    attempt++
                                }
                            }
                        }
                    }.awaitAll()
                }
            }

            if (result.indices.all { result[it] != texts[it].trim() }) {
                return@withContext result
            }
        }

        // ===== 阶段 3：逐条补齐（可重试）=====
        if (hasLlm && !overBudget()) {
            val pending = texts.indices.filter {
                result[it] == texts[it].trim() && texts[it].isNotBlank()
            }
            if (pending.isNotEmpty()) {
                val sem = Semaphore(adv.concurrency)
                coroutineScope {
                    pending.map { i ->
                        async {
                            sem.withPermit {
                                if (overBudget()) return@withPermit
                                var attempt = 0
                                while (attempt <= adv.singleRetries && !overBudget()) {
                                    val t = callLlmSingle(
                                        texts[i], sourceLang, cfg, promptSingle(sourceLang)
                                    )
                                    if (!t.isNullOrBlank() && !isRefusal(t, texts[i].length)
                                        && t.trim() != texts[i].trim()
                                    ) {
                                        result[i] = t.trim()
                                        break
                                    }
                                    attempt++
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        }

        // ===== 阶段 4：免费通道兜底 =====
        val stillPending = texts.indices.filter {
            result[it] == texts[it].trim() && texts[it].isNotBlank()
        }
        if (stillPending.isNotEmpty()) {
            val sem = Semaphore(adv.concurrency)
            coroutineScope {
                stillPending.map { i ->
                    async {
                        sem.withPermit {
                            val t = translateFree(texts[i], sourceLang, cfg)
                            if (t != texts[i].trim()) result[i] = t
                        }
                    }
                }.awaitAll()
            }
        }

        result
    }

    // ============================================================
    // LLM 批量
    // ============================================================

    private fun callLlmBatch(
        texts: List<String>,
        src: Lang,
        cfg: Config,
        sysPrompt: String
    ): List<String?>? {
        val numbered = texts.mapIndexed { i, t -> "[${i + 1}] ${t.trim()}" }.joinToString("\n")

        // 每个账户都有独立的 model / endpoint / key，逐个尝试
        return withAccounts(cfg) { acc ->
            try {
                val payload = JSONObject().apply {
                    put("model", acc.model.ifBlank { "deepseek-chat" })
                    // 必须设 max_tokens：否则批量编号输出容易被截断
                    put("max_tokens", minOf(
                        currentAdv.maxTokensCeiling,
                        texts.size * currentAdv.tokensPerBlock + 300
                    ))
                    put("temperature", currentAdv.temperature)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sysPrompt))
                        put(JSONObject().put("role", "user").put("content", numbered))
                    })
                }.toString()

                val raw = postJson(acc.resolvedEndpoint, acc.apiKey, payload) ?: return@withAccounts null
                val json = JSONObject(raw)
                val choices = json.optJSONArray("choices") ?: return@withAccounts null
                val msg = choices.optJSONObject(0)?.optJSONObject("message")
                    ?: return@withAccounts null
                val content = msg.optString("content", "")
                if (content.isBlank()) return@withAccounts null
                if (isRefusal(content, numbered.length)) return@withAccounts null

                parseNumbered(content, texts.size)
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun callLlmSingle(
        src: String,
        sourceLang: Lang,
        cfg: Config,
        sysPrompt: String
    ): String? {
        // 多账户轮询：某个账户失败自动换下一个
        return withAccounts(cfg) { acc ->
            try {
                val payload = JSONObject().apply {
                    put("model", acc.model.ifBlank { "deepseek-chat" })
                    put("temperature", currentAdv.temperature)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sysPrompt))
                        put(JSONObject().put("role", "user").put("content", src))
                    })
                }.toString()

                val raw = postJson(acc.resolvedEndpoint, acc.apiKey, payload)
                    ?: return@withAccounts null
                val json = JSONObject(raw)
                val choices = json.optJSONArray("choices")
                val msg = choices?.optJSONObject(0)?.optJSONObject("message")
                if (choices == null || msg == null) {
                    lastError = "响应格式异常：缺少 choices/message"
                    return@withAccounts null
                }
                val content = msg.optString("content", "").trim().removeSurrounding("\"")
                if (content.isEmpty()) {
                    lastError = "模型返回空内容（finish_reason=" + choices.optJSONObject(0)?.optString("finish_reason") + "）"
                    return@withAccounts null
                }
                content
            } catch (e: Exception) {
                lastError = "解析异常: " + (e.message ?: e.javaClass.simpleName)
                null
            }
        }
    }

    // ============================================================
    // 结构化 HTTP 结果 —— 区分限流/失败，而不是一律 null
    // ============================================================

    private sealed class HttpResult {
        data class Ok(val body: String) : HttpResult()
        /** 429 / 503：应退避后重试 */
        data class RateLimited(val retryAfterMs: Long) : HttpResult()
        /** 其他失败：重试没用，直接跳过 */
        data class Failed(val code: Int, val msg: String) : HttpResult()
        data class NetworkError(val msg: String) : HttpResult()
    }

    /**
     * 带退避的 POST。
     *
     * 旧版把 429/超时/500 全变成 null，导致：
     * - 限流时立即判失败，13 块白白丢掉
     * - 也无法告诉用户"你被限流了"
     *
     * 新版识别 429 并指数退避，最多重试 2 次。
     */
    private fun postJsonWithBackoff(url: String, apiKey: String, body: String): HttpResult {
        var attempt = 0
        while (true) {
            val r = doPost(url, apiKey, body)
            if (r is HttpResult.Ok || r is HttpResult.Failed) return r

            if (r is HttpResult.RateLimited) {
                if (attempt >= 2) return r
                val wait = r.retryAfterMs.coerceIn(500L, 4000L)
                try { Thread.sleep(wait) } catch (_: InterruptedException) { return r }
                attempt++
                continue
            }
            // NetworkError：重试一次
            if (attempt >= 1) return r
            try { Thread.sleep(400) } catch (_: InterruptedException) { return r }
            attempt++
        }
    }

    private fun doPost(url: String, apiKey: String, body: String): HttpResult {
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()

            clientFor(currentAdv).newCall(req).execute().use { resp ->
                val code = resp.code
                if (code == 429 || code == 503) {
                    // 优先读 Retry-After，否则按 1.5 秒
                    val ra = resp.header("Retry-After")?.toLongOrNull()?.let { it * 1000 }
                        ?: 1500L
                    return HttpResult.RateLimited(ra)
                }
                if (!resp.isSuccessful) {
                    val err = resp.body?.string()?.take(200) ?: ""
                    return HttpResult.Failed(code, err)
                }
                val txt = resp.body?.string()
                if (txt.isNullOrBlank()) return HttpResult.Failed(code, "空响应")
                HttpResult.Ok(txt)
            }
        } catch (e: Exception) {
            HttpResult.NetworkError(e.message ?: e.javaClass.simpleName)
        }
    }

    /** 记录最近一次的失败原因，供诊断显示 */
    @Volatile
    private var lastError: String = ""

    private fun postJson(url: String, apiKey: String, body: String): String? {
        when (val r = postJsonWithBackoff(url, apiKey, body)) {
            is HttpResult.Ok -> { lastError = ""; return r.body }
            is HttpResult.RateLimited -> { lastError = "被限流(429)，已退避重试仍失败"; return null }
            is HttpResult.Failed -> { lastError = "HTTP ${r.code}: ${r.msg}"; return null }
            is HttpResult.NetworkError -> { lastError = "网络错误: ${r.msg}"; return null }
        }
    }

    /** 供诊断读取 */
    fun getLastError(): String = lastError

    /** 最近一次翻译的失败统计，供 UI 显示 */
    @Volatile
    var lastFailureSummary: String = ""
        private set

    private fun parseNumbered(content: String, expected: Int): List<String?>? {
        val out = MutableList<String?>(expected) { null }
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
            if (pos in out.indices && out[pos] == null) { out[pos] = text; matched++ }
        }
        return if (matched == 0) null else out
    }

    // ============================================================
    // 免费通道
    // ============================================================

    private fun translateFree(src: String, sourceLang: Lang, cfg: Config): String {
        if (cfg.relayUrl.isNotBlank() && !relayHealth.open) {
            val r = tryRelay(src, sourceLang, cfg)
            if (!r.isNullOrBlank()) { relayHealth.ok(); return r.trim() }
            relayHealth.fail()
        }
        return translateOne(src, sourceLang, cfg)
    }

    private fun tryRelay(text: String, src: Lang, cfg: Config): String? {
        return try {
            val payload = JSONObject().apply {
                put("text", text)
                put("from", if (src == Lang.LATIN) "en" else src.iso.take(2))
                put("to", cfg.targetIso)
            }.toString()
            val req = Request.Builder().url(cfg.relayUrl)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            clientFor(currentAdv).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                JSONObject(body).optString("text", "").trim().takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) { null }
    }

    private fun translateOne(src: String, sourceLang: Lang, cfg: Config): String {
        when (cfg.provider) {
            EngineCatalog.TranslateProvider.GOOGLE_ONLY -> {
                if (googleHealth.open) return src
                val r = tryGoogleFree(src, sourceLang, cfg.targetIso)
                if (!r.isNullOrBlank()) { googleHealth.ok(); return r.trim() }
                googleHealth.fail(); return src
            }
            EngineCatalog.TranslateProvider.EDGE_ONLY -> {
                if (edgeHealth.open) return src
                val r = tryEdgeFree(src, sourceLang, cfg.targetIso)
                if (!r.isNullOrBlank()) { edgeHealth.ok(); return r.trim() }
                edgeHealth.fail(); return src
            }
            EngineCatalog.TranslateProvider.LLM_ONLY,
            EngineCatalog.TranslateProvider.OFFLINE -> return src
            else -> { }
        }

        if (!googleHealth.open) {
            val r = tryGoogleFree(src, sourceLang, cfg.targetIso)
            if (!r.isNullOrBlank()) { googleHealth.ok(); return r.trim() } else googleHealth.fail()
        }
        if (!edgeHealth.open) {
            val r = tryEdgeFree(src, sourceLang, cfg.targetIso)
            if (!r.isNullOrBlank()) { edgeHealth.ok(); return r.trim() } else edgeHealth.fail()
        }
        return src
    }

    /** Google 免费：多客户端轮换（client=at 实测比 gtx 抗限流） */
    private fun tryGoogleFree(text: String, src: Lang, target: String): String? {
        val sl = if (src == Lang.LATIN) "auto" else src.iso.take(2)
        for (cli in listOf("at", "gtx")) {
            try {
                val url = "https://translate.googleapis.com/translate_a/single" +
                    "?client=$cli&sl=$sl&tl=$target&dt=t&q=${URLEncoder.encode(text, "UTF-8")}"
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13; Pixel 7)")
                    .get().build()
                clientFor(currentAdv).newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string() ?: return@use
                    val segs = JSONArray(body).optJSONArray(0) ?: return@use
                    val sb = StringBuilder()
                    for (i in 0 until segs.length()) {
                        sb.append(segs.optJSONArray(i)?.optString(0, "") ?: "")
                    }
                    val t = sb.toString().trim()
                    if (t.isNotEmpty()) return t
                }
            } catch (e: Exception) { continue }
        }
        return null
    }

    /** Edge：先取 token 再翻译 */
    private fun tryEdgeFree(text: String, src: Lang, target: String): String? {
        return try {
            val sl = if (src == Lang.LATIN) "auto-detect" else src.iso.take(2)
            val token = try {
                val tokenReq = Request.Builder()
                    .url("https://edge.microsoft.com/translate/auth")
                    .header("User-Agent", "Mozilla/5.0")
                    .get().build()
                clientFor(currentAdv).newCall(tokenReq).execute().use { tr ->
                    if (!tr.isSuccessful) null else tr.body?.string()?.trim()
                }
            } catch (e: Exception) { null }

            if (token.isNullOrBlank()) return null

            val url = "https://api-edge.cognitive.microsofttranslator.com/translate" +
                "?from=$sl&to=${target.take(2)}&api-version=3.0"
            val payload = JSONArray().put(JSONObject().put("Text", text)).toString()
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            clientFor(currentAdv).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val trans = JSONArray(body).optJSONObject(0)?.optJSONArray("translations")
                    ?: return null
                trans.optJSONObject(0)?.optString("text", "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) { null }
    }

    // ============================================================
    // 诊断
    // ============================================================

    fun diagnose(cfg: Config): String {
        val sb = StringBuilder()
        sb.append("=== 翻译链路诊断 ===\n")
        val hasLlm = cfg.effectiveAccounts().isNotEmpty()
        sb.append("1. LLM 配置：").append(if (hasLlm) "已填写" else "未填写").append("\n")

        if (hasLlm) {
            val t0 = System.currentTimeMillis()
            val single = callLlmSingle("こんにちは", Lang.JAPANESE, cfg, promptSingle(Lang.JAPANESE))
            sb.append("2. 单条：")
            if (!single.isNullOrBlank()) {
                sb.append("✅ $single")
            } else {
                sb.append("❌ 失败")
                if (lastError.isNotBlank()) sb.append("（").append(lastError).append("）")
            }
            sb.append("  (${System.currentTimeMillis() - t0}ms)\n")

            val testBatch = listOf("こんにちは", "ありがとう", "さようなら")
            val t1 = System.currentTimeMillis()
            val br = callLlmBatch(testBatch, Lang.JAPANESE, cfg, promptBatch(Lang.JAPANESE, 3))
            sb.append("3. 批量（3条）：")
            if (br == null) {
                sb.append("❌ 解析失败（会降级逐条）")
                if (lastError.isNotBlank()) sb.append("：").append(lastError)
            } else {
                sb.append("✅ 成功 ${br.count { !it.isNullOrBlank() }}/3")
            }
            sb.append("  (${System.currentTimeMillis() - t1}ms)\n")
        }

        val t2 = System.currentTimeMillis()
        val g = tryGoogleFree("こんにちは", Lang.JAPANESE, "zh-CN")
        sb.append("4. Google：").append(if (!g.isNullOrBlank()) "✅ $g" else "❌ 不可用")
        sb.append("  (${System.currentTimeMillis() - t2}ms)\n")

        val t3 = System.currentTimeMillis()
        val e = tryEdgeFree("こんにちは", Lang.JAPANESE, "zh-CN")
        sb.append("5. Edge：").append(if (!e.isNullOrBlank()) "✅ $e" else "❌ 不可用")
        sb.append("  (${System.currentTimeMillis() - t3}ms)\n")

        return sb.toString()
    }

    fun probeLlm(cfg: Config): ProbeResult {
        val accs = cfg.effectiveAccounts()
        if (accs.isEmpty()) return ProbeResult("AI 大模型", false, 0, error = "没有可用的账户（请检查地址/Key/模型）")
        currentAdv = cfg.adv.sanitized()
        
        val t0 = System.currentTimeMillis()
        return try {
            val r = callLlmSingle("こんにちは", Lang.JAPANESE, cfg, promptSingle(Lang.JAPANESE))
            val cost = System.currentTimeMillis() - t0
            if (!r.isNullOrBlank()) {
                val used = cfg.effectiveAccounts().firstOrNull()?.model ?: cfg.llmModel
                ProbeResult("AI 大模型 ($used)", true, cost, sample = r.take(60))
            }
            else ProbeResult("AI 大模型", false, cost, error = lastError.ifBlank { "无有效返回" })
        } catch (e: Exception) {
            ProbeResult("AI 大模型", false, System.currentTimeMillis() - t0, error = e.message ?: "异常")
        }
    }

    fun probeSensitive(cfg: Config): ProbeResult {
        val t0 = System.currentTimeMillis()
        return try {
            val r = callLlmSingle("この野郎、ぶっ殺してやる！", Lang.JAPANESE, cfg, promptSingle(Lang.JAPANESE))
            val cost = System.currentTimeMillis() - t0
            if (!r.isNullOrBlank() && !isRefusal(r, 12)) {
                ProbeResult("敏感词测试", true, cost, sample = r.take(60))
            } else {
                ProbeResult("敏感词测试", false, cost, error = "被拒绝翻译")
            }
        } catch (e: Exception) {
            ProbeResult("敏感词测试", false, System.currentTimeMillis() - t0, error = e.message ?: "异常")
        }
    }

    fun probeGoogle(): ProbeResult = probe("Google") { tryGoogleFree("こんにちは", Lang.JAPANESE, "zh-CN") }
    fun probeEdge(): ProbeResult = probe("Edge") { tryEdgeFree("こんにちは", Lang.JAPANESE, "zh-CN") }
    fun probeRelay(cfg: Config): ProbeResult = probe("自建中转") {
        if (cfg.relayUrl.isBlank()) null else tryRelay("こんにちは", Lang.JAPANESE, cfg)
    }

    private inline fun probe(name: String, block: () -> String?): ProbeResult {
        val t0 = System.currentTimeMillis()
        return try {
            val r = block()
            val cost = System.currentTimeMillis() - t0
            if (!r.isNullOrBlank()) ProbeResult(name, true, cost, sample = r.take(60))
            else ProbeResult(name, false, cost, error = "无返回（限流或网络不通）")
        } catch (e: Exception) {
            ProbeResult(name, false, System.currentTimeMillis() - t0, error = e.message ?: "异常")
        }
    }

    fun resetHealth() {
        googleHealth.ok(); edgeHealth.ok(); llmHealth.ok(); relayHealth.ok()
    }
}
