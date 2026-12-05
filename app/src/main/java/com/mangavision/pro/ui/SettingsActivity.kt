package com.mangavision.pro.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.mangavision.pro.R
import com.mangavision.pro.BuildConfig
import com.mangavision.pro.databinding.ActivitySettingsBinding
import com.mangavision.pro.engine.AdvancedConfig
import com.mangavision.pro.engine.EngineCatalog
import com.mangavision.pro.engine.LlmProviders
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.update.UpdateChecker
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var prefs: Prefs

    private var selectedTranslate = EngineCatalog.TranslateProvider.AUTO
    private var selectedOcr = EngineCatalog.OcrProvider.AUTO
    private var selectedProvider = LlmProviders.byId("deepseek")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)

                // 状态栏 inset 加到固定顶栏
        ViewCompat.setOnApplyWindowInsetsListener(b.settingsHeader) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(v.paddingLeft, bars.top + 10, v.paddingRight, v.paddingBottom)
            insets
        }
        // 导航栏 inset 加到 ScrollView 底部 padding
        ViewCompat.setOnApplyWindowInsetsListener(b.scrollRoot) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, nav.bottom)
            insets
        }

        loadAll()
        wireEvents()
    }

    // ============================================================
    // 载入
    // ============================================================

    private fun loadAll() {
        // 模型
        selectedProvider = prefs.llmProvider
        b.btnLlmProvider.text = selectedProvider.name
        b.textProviderNote.text = selectedProvider.note
        b.editApiUrl.setText(prefs.llmUrl.ifBlank { selectedProvider.endpoint })
        b.editApiKey.setText(prefs.llmKey)
        b.editModel.setText(prefs.llmModel.ifBlank { selectedProvider.defaultModel })

        // 翻译 / OCR
        selectedTranslate = prefs.translateProvider
        updateTranslateLabel(selectedTranslate)
        selectedOcr = prefs.ocrProvider
        updateOcrLabel(selectedOcr)
        b.editRelay.setText(prefs.relayUrl)
        b.editOcrKey.setText(prefs.ocrSpaceKey)

        // 高级参数
        val a = prefs.advanced()
        b.editWholeRetries.setText(a.wholePageRetries.toString())
        b.editChunkRetries.setText(a.chunkRetries.toString())
        b.editSingleRetries.setText(a.singleRetries.toString())
        b.editConcurrency.setText(a.concurrency.toString())
        b.editChunkSize.setText(a.chunkSize.toString())
        b.editConnectTimeout.setText(a.connectTimeoutSec.toString())
        b.editReadTimeout.setText(a.readTimeoutSec.toString())
        b.editTokensPerBlock.setText(a.tokensPerBlock.toString())
        b.editMaxTokens.setText(a.maxTokensCeiling.toString())
        b.editTemperature.setText(a.temperature.toString())
        b.editBudgetMax.setText(a.budgetMaxMs.toString())
        b.checkPreferWhole.isChecked = a.preferWholePage
        b.checkBackoff.isChecked = a.backoffOnRateLimit

        // 外观
        b.checkVertical.isChecked = a.verticalOutput
        b.checkSfx.isChecked = a.translateSfx
        b.editMinFont.setText(a.minFontSize.toString())
        b.editMaxFont.setText(a.maxFontSize.toString())
        b.editPadding.setText(a.textPadding.toString())

        b.textVersionInfo.text = "当前版本 v${BuildConfig.VERSION_NAME}"
    }

    /** 快捷跳转：滚动到指定卡片 */
    private fun scrollTo(tag: String) {
        val target = when (tag) {
            "cardModel" -> b.cardModel
            "cardTranslate" -> b.cardTranslate
            "cardOcr" -> b.cardOcr
            "cardAdvanced" -> b.cardAdvanced
            "cardAppearance" -> b.cardAppearance
            "cardAbout" -> b.cardAbout
            else -> return
        }
        // 让目标卡片停在顶栏下方
        b.scrollRoot.post {
            b.scrollRoot.smoothScrollTo(0, target.top - b.settingsHeader.height)
        }
    }

    private fun wireEvents() {
        b.btnBack.setOnClickListener { finish() }

        b.btnSaveTop.setOnClickListener { save() }

        b.chipModel.setOnClickListener { scrollTo("cardModel") }

        b.chipTranslate.setOnClickListener { scrollTo("cardTranslate") }

        b.chipOcr.setOnClickListener { scrollTo("cardOcr") }

        b.chipAdvanced.setOnClickListener { scrollTo("cardAdvanced") }

        b.chipAppearance.setOnClickListener { scrollTo("cardAppearance") }

        b.chipAbout.setOnClickListener { scrollTo("cardAbout") }

        b.btnLlmProvider.setOnClickListener { pickProvider() }
        b.btnModelPick.setOnClickListener { pickModel() }
        b.btnTranslateProvider.setOnClickListener { pickTranslate() }
        b.btnOcrProvider.setOnClickListener { pickOcr() }

        b.btnPresetDefault.setOnClickListener { applyPreset(AdvancedConfig.DEFAULT) }
        b.btnPresetFast.setOnClickListener { applyPreset(AdvancedConfig.FAST) }
        b.btnPresetSafe.setOnClickListener { applyPreset(AdvancedConfig.SAFE) }

        b.btnTestLlm.setOnClickListener { testLlm() }
        b.btnTestSensitive.setOnClickListener { testSensitive() }
        b.btnDiagnose.setOnClickListener { diagnose() }
        b.btnTestGoogle.setOnClickListener { testFree("google") }
        b.btnTestEdge.setOnClickListener { testFree("edge") }

        b.btnSave.setOnClickListener { save() }
        b.btnCheckUpdate.setOnClickListener { checkUpdate() }
    }

    // ============================================================
    // 选择器
    // ============================================================

    private fun pickProvider() {
        val items = LlmProviders.all.map {
            PickerSheet.Item(it.id, it.name, it.note, icon = iconForProvider(it.id))
        }
        PickerSheet.show(
            context = this,
            title = "选择大模型服务商",
            subtitle = "共 ${items.size} 家，选好后自动填接口地址",
            items = items,
            selectedId = selectedProvider.id
        ) { picked ->
            selectedProvider = LlmProviders.byId(picked.id)
            b.btnLlmProvider.text = selectedProvider.name
            b.textProviderNote.text = selectedProvider.note
            if (selectedProvider.endpoint.isNotBlank()) {
                b.editApiUrl.setText(selectedProvider.endpoint)
            }
            b.editModel.setText(selectedProvider.defaultModel)
            prefs.providerId = selectedProvider.id
        }
    }

    /** 给每个服务商一个辨识度高的图标 */
    private fun iconForProvider(id: String): String = when (id) {
        "deepseek" -> "🐋"
        "siliconflow" -> "🌊"
        "qwen" -> "☁️"
        "moonshot" -> "🌙"
        "zhipu" -> "🧠"
        "doubao" -> "🫘"
        "baichuan" -> "🏔️"
        "minimax" -> "🎯"
        "openai" -> "🤖"
        "anthropic" -> "🎭"
        "gemini" -> "✨"
        "xai" -> "🚀"
        "mistral" -> "🌬️"
        "groq" -> "⚡"
        "openrouter" -> "🔀"
        "together" -> "🤝"
        "fireworks" -> "🎆"
        "deepinfra" -> "🏗️"
        "perplexity" -> "🔎"
        "ollama" -> "🦙"
        "lmstudio" -> "💻"
        else -> "🔧"
    }

    private fun pickModel() {
        val models = selectedProvider.models
        if (models.isEmpty()) {
            Toast.makeText(this, "该服务商无预设模型，请手动填写", Toast.LENGTH_SHORT).show()
            return
        }
        PickerSheet.show(
            context = this,
            title = "选择模型",
            subtitle = selectedProvider.name,
            items = models.map { PickerSheet.Item(it, it, "", icon = "🧩") },
            selectedId = b.editModel.text?.toString()?.trim()
        ) { picked ->
            b.editModel.setText(picked.id)
        }
    }

    private fun pickTranslate() {
        val items = EngineCatalog.TranslateProvider.entries
        PickerSheet.show(
            context = this,
            title = "选择翻译方式",
            subtitle = "不同方式的译文质量与速度差异很大",
            items = items.map {
                PickerSheet.Item(it.id, it.display, it.desc, icon = iconForTranslate(it))
            },
            selectedId = selectedTranslate.id
        ) { picked ->
            val p = items.first { it.id == picked.id }
            updateTranslateLabel(p)
        }
    }

    private fun iconForTranslate(p: EngineCatalog.TranslateProvider): String = when (p) {
        EngineCatalog.TranslateProvider.AUTO -> "🔄"
        EngineCatalog.TranslateProvider.LLM_ONLY -> "🤖"
        EngineCatalog.TranslateProvider.GOOGLE_ONLY -> "🌐"
        EngineCatalog.TranslateProvider.EDGE_ONLY -> "🪟"
        EngineCatalog.TranslateProvider.OFFLINE -> "📴"
    }

    private fun pickOcr() {
        val items = EngineCatalog.OcrProvider.entries
        PickerSheet.show(
            context = this,
            title = "选择文字识别引擎",
            subtitle = "离线引擎不耗流量，在线引擎识图更准",
            items = items.map {
                PickerSheet.Item(
                    it.id,
                    it.display + if (it.offline) "  · 离线" else "  · 在线",
                    it.desc,
                    icon = iconForOcr(it)
                )
            },
            selectedId = selectedOcr.id
        ) { picked ->
            val p = items.first { it.id == picked.id }
            updateOcrLabel(p)
        }
    }

    private fun iconForOcr(p: EngineCatalog.OcrProvider): String = when (p) {
        EngineCatalog.OcrProvider.AUTO -> "🎯"
        EngineCatalog.OcrProvider.MLKIT_CHINESE -> "🀄"
        EngineCatalog.OcrProvider.MLKIT_JAPANESE -> "🗾"
        EngineCatalog.OcrProvider.MLKIT_KOREAN -> "🇰🇷"
        EngineCatalog.OcrProvider.MLKIT_LATIN -> "🔤"
        EngineCatalog.OcrProvider.OCRSPACE -> "☁️"
        EngineCatalog.OcrProvider.HYBRID -> "🧬"
    }

    private fun updateTranslateLabel(p: EngineCatalog.TranslateProvider) {
        selectedTranslate = p
        b.btnTranslateProvider.text = p.display
        b.textTranslateDesc.text = p.desc
    }

    private fun updateOcrLabel(p: EngineCatalog.OcrProvider) {
        selectedOcr = p
        b.btnOcrProvider.text = p.display
        b.textOcrDesc.text = p.desc
        b.layoutOcrKey.visibility =
            if (p == EngineCatalog.OcrProvider.OCRSPACE) View.VISIBLE else View.GONE
    }

    // ============================================================
    // 预设
    // ============================================================

    private fun applyPreset(a: AdvancedConfig) {
        b.editWholeRetries.setText(a.wholePageRetries.toString())
        b.editChunkRetries.setText(a.chunkRetries.toString())
        b.editSingleRetries.setText(a.singleRetries.toString())
        b.editConcurrency.setText(a.concurrency.toString())
        b.editChunkSize.setText(a.chunkSize.toString())
        b.editConnectTimeout.setText(a.connectTimeoutSec.toString())
        b.editReadTimeout.setText(a.readTimeoutSec.toString())
        b.editTokensPerBlock.setText(a.tokensPerBlock.toString())
        b.editMaxTokens.setText(a.maxTokensCeiling.toString())
        b.editTemperature.setText(a.temperature.toString())
        b.editBudgetMax.setText(a.budgetMaxMs.toString())
        b.checkPreferWhole.isChecked = a.preferWholePage
        b.checkBackoff.isChecked = a.backoffOnRateLimit
        Toast.makeText(this, "已套用预设，点保存生效", Toast.LENGTH_SHORT).show()
    }

    // ============================================================
    // 保存
    // ============================================================

    private fun intOf(edit: android.widget.EditText, def: Int): Int =
        edit.text?.toString()?.trim()?.toIntOrNull() ?: def

    private fun longOf(edit: android.widget.EditText, def: Long): Long =
        edit.text?.toString()?.trim()?.toLongOrNull() ?: def

    private fun floatOf(edit: android.widget.EditText, def: Float): Float =
        edit.text?.toString()?.trim()?.toFloatOrNull() ?: def

    private fun save() {
        val d = AdvancedConfig.DEFAULT
        val adv = AdvancedConfig(
            wholePageRetries = intOf(b.editWholeRetries, d.wholePageRetries),
            chunkRetries = intOf(b.editChunkRetries, d.chunkRetries),
            singleRetries = intOf(b.editSingleRetries, d.singleRetries),
            concurrency = intOf(b.editConcurrency, d.concurrency),
            chunkSize = intOf(b.editChunkSize, d.chunkSize),
            connectTimeoutSec = intOf(b.editConnectTimeout, d.connectTimeoutSec),
            readTimeoutSec = intOf(b.editReadTimeout, d.readTimeoutSec),
            tokensPerBlock = intOf(b.editTokensPerBlock, d.tokensPerBlock),
            maxTokensCeiling = intOf(b.editMaxTokens, d.maxTokensCeiling),
            temperature = floatOf(b.editTemperature, d.temperature.toFloat()).toDouble(),
            budgetMaxMs = longOf(b.editBudgetMax, d.budgetMaxMs),
            preferWholePage = b.checkPreferWhole.isChecked,
            backoffOnRateLimit = b.checkBackoff.isChecked,
            verticalOutput = b.checkVertical.isChecked,
            translateSfx = b.checkSfx.isChecked,
            minFontSize = floatOf(b.editMinFont, d.minFontSize),
            maxFontSize = floatOf(b.editMaxFont, d.maxFontSize),
            textPadding = floatOf(b.editPadding, d.textPadding)
        )

        prefs.providerId = selectedProvider.id
        prefs.llmUrl = b.editApiUrl.text?.toString()?.trim() ?: ""
        prefs.llmKey = b.editApiKey.text?.toString()?.trim() ?: ""
        prefs.llmModel = b.editModel.text?.toString()?.trim()?.ifBlank { selectedProvider.defaultModel }
            ?: selectedProvider.defaultModel
        prefs.translateProviderId = selectedTranslate.id
        prefs.ocrProviderId = selectedOcr.id
        prefs.relayUrl = b.editRelay.text?.toString()?.trim() ?: ""
        prefs.ocrSpaceKey = b.editOcrKey.text?.toString()?.trim() ?: ""
        prefs.saveAdvanced(adv)

        Toast.makeText(this, "已保存（参数已钳制到安全范围）", Toast.LENGTH_SHORT).show()
        finish()
    }

    // ============================================================
    // 测试
    // ============================================================

    private fun buildCfg(): TranslateEngine.Config = TranslateEngine.Config(
        llmApiUrl = b.editApiUrl.text?.toString()?.trim() ?: "",
        llmApiKey = b.editApiKey.text?.toString()?.trim() ?: "",
        llmModel = b.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
            ?: "deepseek-chat",
        useLlm = true,
        provider = selectedTranslate,
        relayUrl = b.editRelay.text?.toString()?.trim() ?: "",
        adv = prefs.advanced()
    )

    private fun showResult(text: String) {
        b.textTestResult.visibility = View.VISIBLE
        b.textTestResult.text = text
    }

    private fun testLlm() {
        val cfg = buildCfg()
        b.btnTestLlm.isEnabled = false
        b.btnTestLlm.text = getString(R.string.testing)
        showResult("正在连接…\n${cfg.llmApiUrl.ifBlank { "（未填写地址）" }}")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { TranslateEngine().probeLlm(cfg) }
            b.btnTestLlm.isEnabled = true
            b.btnTestLlm.text = getString(R.string.btn_test_llm)
            showResult(buildString {
                append(if (r.success) "✅ " else "❌ ")
                append(r.engine).append("  ").append("${r.latencyMs}ms\n")
                if (r.success) append("返回：").append(r.sample)
                else append("原因：").append(r.error)
            })
        }
    }

    private fun testSensitive() {
        val cfg = buildCfg()
        b.btnTestSensitive.isEnabled = false
        showResult("敏感词测试中…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { TranslateEngine().probeSensitive(cfg) }
            b.btnTestSensitive.isEnabled = true
            showResult(buildString {
                append(if (r.success) "✅ 可翻译敏感内容\n" else "❌ 被拒答\n")
                append("耗时 ").append(r.latencyMs).append("ms\n")
                append(if (r.success) r.sample else r.error)
            })
        }
    }

    private fun diagnose() {
        val cfg = buildCfg()
        b.btnDiagnose.isEnabled = false
        showResult("诊断中，约 10~30 秒…")
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) { TranslateEngine().diagnose(cfg) }
            b.btnDiagnose.isEnabled = true
            showResult(report)
        }
    }

    private fun testFree(which: String) {
        showResult("测试中…")
        lifecycleScope.launch {
            val engine = TranslateEngine()
            val r = withContext(Dispatchers.IO) {
                if (which == "google") engine.probeGoogle() else engine.probeEdge()
            }
            showResult(buildString {
                append(if (r.success) "✅ " else "❌ ")
                append(r.engine).append("  ").append(r.latencyMs).append("ms\n")
                append(if (r.success) r.sample else r.error)
            })
        }
    }

    private fun checkUpdate() {
        b.btnCheckUpdate.isEnabled = false
        b.btnCheckUpdate.text = getString(R.string.update_checking)
        lifecycleScope.launch {
            val info = UpdateChecker.check(BuildConfig.VERSION_NAME)
            b.btnCheckUpdate.isEnabled = true
            b.btnCheckUpdate.text = getString(R.string.btn_check_update)
            if (info == null) {
                Toast.makeText(this@SettingsActivity, "已是最新 v${BuildConfig.VERSION_NAME}",
                    Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("发现新版本 v${info.versionName}")
                .setMessage(info.notes.take(500).ifBlank { "包含优化与修复" })
                .setPositiveButton("立即更新") { _, _ ->
                    val id = UpdateChecker.download(this@SettingsActivity, info)
                    Toast.makeText(
                        this@SettingsActivity,
                        if (id != null) "已开始下载，见通知栏" else "下载启动失败",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setNegativeButton("稍后", null)
                .show()
        }
    }
}
