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
import com.mangavision.pro.engine.ApiAccount
import com.mangavision.pro.engine.AdvancedConfig
import com.mangavision.pro.engine.EngineCatalog
import com.mangavision.pro.engine.LlmProviders
import com.mangavision.pro.engine.RotationPolicy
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

        // 崩溃兜底：设置页任何初始化异常都不应让用户直接闪退，
        // 而是把错误显示出来，便于定位（v4.4.0 递归闪退教训）。
        try {
            loadAll()
        } catch (e: Throwable) {
            val sw = java.io.StringWriter()
            e.printStackTrace(java.io.PrintWriter(sw))
            android.util.Log.e("SettingsActivity", "loadAll failed", e)
            Toast.makeText(this, "初始化异常：${e.message}", Toast.LENGTH_LONG).show()
            b.textTestResult.visibility = View.VISIBLE
            b.textTestResult.text = "设置页初始化失败：\n${sw.toString().take(900)}"
        }

        try {
            wireEvents()
        } catch (e: Throwable) {
            android.util.Log.e("SettingsActivity", "wireEvents failed", e)
        }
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

        // 多账户
        loadAccounts()
        b.btnRotation.text = rotation.display
        b.textRotationDesc.text = rotation.desc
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

    // ============================================================
    // 多 API 账户管理
    // ============================================================

    /** 内存中的账户列表，保存时写回 Prefs */
    private val accountList = mutableListOf<ApiAccount>()
    private var rotation = RotationPolicy.ROUND_ROBIN

    private fun loadAccounts() {
        accountList.clear()
        accountList.addAll(prefs.accounts())
        // 若一个都没有，用当前表单内容建一个，保证至少能工作
        if (accountList.isEmpty()) {
            val url = b.editApiUrl.text?.toString()?.trim().orEmpty()
            val key = b.editApiKey.text?.toString()?.trim().orEmpty()
            val model = b.editModel.text?.toString()?.trim().orEmpty()
            if (url.isNotBlank() || key.isNotBlank()) {
                accountList.add(
                    ApiAccount(
                        id = newAccountId(),
                        providerId = selectedProvider.id,
                        name = selectedProvider.name,
                        endpoint = url,
                        apiKey = key,
                        model = model
                    )
                )
            }
        }
        rotation = prefs.rotationPolicy
        renderAccounts()
    }

    private fun newAccountId(): String =
        "acc_" + System.currentTimeMillis() + "_" + (1000..9999).random()

    private fun renderAccounts() {
        b.containerAccounts.removeAllViews()
        b.textAccountCount.text = "${accountList.size} 个账户"

        if (accountList.isEmpty()) {
            val tv = android.widget.TextView(this).apply {
                text = "还没有账户，点下方「添加账户」"
                textSize = 12f
                setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, R.color.text_hint))
                setPadding(0, 12, 0, 12)
            }
            b.containerAccounts.addView(tv)
            return
        }

        accountList.forEachIndexed { index, acc ->
            val item = com.mangavision.pro.databinding.ItemAccountBinding.inflate(
                layoutInflater, b.containerAccounts, false
            )
            item.textAccIcon.text = iconForProvider(acc.providerId)
            item.textAccName.text = acc.label
            item.textAccModel.text = "${acc.endpoint.take(46)}${if (acc.endpoint.length > 46) "…" else ""}"
            item.checkAccEnabled.isChecked = acc.enabled
            item.checkAccEnabled.setOnCheckedChangeListener { _, checked ->
                accountList[index] = acc.copy(enabled = checked)
                prefs.saveAccounts(accountList)
            }
            // 点击整行进入编辑
            item.root.setOnClickListener { editAccountDialog(index) }
            item.btnAccDelete.setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("删除账户")
                    .setMessage("确定删除「${acc.label}」？")
                    .setPositiveButton("删除") { _, _ ->
                        accountList.removeAt(index)
                        prefs.saveAccounts(accountList)
                        renderAccounts()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            b.containerAccounts.addView(item.root)
        }
    }

    /** 新增/编辑账户弹窗 */
    private fun editAccountDialog(index: Int?) {
        val isNew = index == null
        val init = if (isNew) ApiAccount(
            id = newAccountId(),
            providerId = selectedProvider.id,
            name = "",
            endpoint = selectedProvider.endpoint,
            apiKey = "",
            model = selectedProvider.defaultModel
        ) else accountList[index!!]

        var workingProvider = LlmProviders.byId(init.providerId)

        val binding = com.mangavision.pro.databinding.DialogAccountBinding.inflate(layoutInflater)
        binding.btnDlgProvider.text = workingProvider.name
        binding.editDlgName.setText(init.name)
        binding.editDlgEndpoint.setText(init.endpoint)
        binding.editDlgKey.setText(init.apiKey)
        binding.editDlgModel.setText(init.model)

        binding.btnDlgProvider.setOnClickListener {
            val items = LlmProviders.all
            PickerSheet.show(
                context = this,
                title = "选择服务商",
                items = items.map {
                    PickerSheet.Item(it.id, it.name, it.note, icon = iconForProvider(it.id))
                },
                selectedId = workingProvider.id
            ) { picked ->
                workingProvider = LlmProviders.byId(picked.id)
                binding.btnDlgProvider.text = workingProvider.name
                // 该服务商独立保存：如果已有该服务商的账户，自动带出其地址
                val existing = accountList.firstOrNull { it.providerId == workingProvider.id }
                binding.editDlgEndpoint.setText(
                    existing?.endpoint ?: workingProvider.endpoint
                )
                binding.editDlgModel.setText(
                    existing?.model ?: workingProvider.defaultModel
                )
            }
        }

        binding.btnDlgPickModel.setOnClickListener {
            val models = workingProvider.models
            if (models.isEmpty()) {
                Toast.makeText(this, "该服务商无预设模型，请直接填写", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            PickerSheet.show(
                context = this,
                title = "推荐模型",
                subtitle = workingProvider.name,
                items = models.map { PickerSheet.Item(it, it, "", icon = "🧩") }
            ) { picked ->
                binding.editDlgModel.setText(picked.id)
            }
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isNew) "添加账户" else "编辑账户")
            .setView(binding.root)
            .setPositiveButton("保存") { _, _ ->
                val acc = init.copy(
                    providerId = workingProvider.id,
                    name = binding.editDlgName.text?.toString()?.trim().orEmpty(),
                    endpoint = binding.editDlgEndpoint.text?.toString()?.trim().orEmpty(),
                    apiKey = binding.editDlgKey.text?.toString()?.trim().orEmpty(),
                    model = binding.editDlgModel.text?.toString()?.trim().orEmpty()
                )
                if (acc.endpoint.isBlank() || acc.apiKey.isBlank() || acc.model.isBlank()) {
                    Toast.makeText(this, "地址/Key/模型 都必填", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (isNew) accountList.add(acc) else accountList[index!!] = acc
                prefs.saveAccounts(accountList)
                renderAccounts()
                Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickRotation() {
        PickerSheet.show(
            context = this,
            title = "调度策略",
            subtitle = "多个账户如何分配请求",
            items = RotationPolicy.entries.map {
                PickerSheet.Item(it.id, it.display, it.desc, icon = iconForRotation(it))
            },
            selectedId = rotation.id
        ) { picked ->
            rotation = RotationPolicy.byId(picked.id)
            prefs.rotationPolicyId = rotation.id
            b.btnRotation.text = rotation.display
            b.textRotationDesc.text = rotation.desc
        }
    }

    private fun iconForRotation(p: RotationPolicy): String = when (p) {
        RotationPolicy.ROUND_ROBIN -> "🔄"
        RotationPolicy.FAILOVER -> "🛟"
        RotationPolicy.FASTEST -> "⚡"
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


        b.btnAddAccount.setOnClickListener { editAccountDialog(null) }


        b.btnRotation.setOnClickListener { pickRotation() }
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

        prefs.saveAccounts(accountList)

        prefs.rotationPolicyId = rotation.id

        Toast.makeText(this, "已保存（参数已钳制到安全范围）", Toast.LENGTH_SHORT).show()
        finish()
    }

    // ============================================================
    // 测试
    // ============================================================

    private fun buildCfg(): TranslateEngine.Config {
        // 若内存里还没有账户，用表单现值临时构造一个，保证测试能跑
        val accs = accountList.toList().ifEmpty {
            listOf(
                ApiAccount(
                    id = "temp",
                    providerId = selectedProvider.id,
                    name = selectedProvider.name,
                    endpoint = b.editApiUrl.text?.toString()?.trim().orEmpty(),
                    apiKey = b.editApiKey.text?.toString()?.trim().orEmpty(),
                    model = b.editModel.text?.toString()?.trim()
                        ?.ifBlank { selectedProvider.defaultModel }.orEmpty()
                )
            )
        }
        return TranslateEngine.Config(
            llmApiUrl = b.editApiUrl.text?.toString()?.trim() ?: "",
            llmApiKey = b.editApiKey.text?.toString()?.trim() ?: "",
            llmModel = b.editModel.text?.toString()?.trim()
                ?.ifBlank { selectedProvider.defaultModel } ?: selectedProvider.defaultModel,
            useLlm = true,
            provider = selectedTranslate,
            relayUrl = b.editRelay.text?.toString()?.trim() ?: "",
            adv = prefs.advanced(),
            accounts = accs,
            rotation = rotation
        )
    }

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
