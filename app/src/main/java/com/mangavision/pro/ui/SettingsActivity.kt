package com.mangavision.pro.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.mangavision.pro.BuildConfig
import com.mangavision.pro.R
import com.mangavision.pro.databinding.ActivitySettingsBinding
import com.mangavision.pro.engine.AdvancedConfig
import com.mangavision.pro.engine.ApiAccount
import com.mangavision.pro.engine.EngineCatalog
import com.mangavision.pro.engine.LlmProviders
import com.mangavision.pro.engine.RotationPolicy
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.update.UpdateChecker
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页。
 *
 * 设计原则（v4.5.0 重构）：
 * - **账户列表是唯一数据源**，不再有「顶部单份表单 + 账户列表」两套并存
 * - 每个账户独立保存 服务商/地址/Key/模型
 * - 服务商支持自定义增删
 * - 接口地址自动补 /chat/completions 后缀
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var prefs: Prefs

    /** 内存账户列表，点保存才落盘 */
    private val accountList = mutableListOf<ApiAccount>()
    private var rotation = RotationPolicy.ROUND_ROBIN

    /** 下载更新任务，开始新下载前先取消旧的 */
    private var downloadJob: kotlinx.coroutines.Job? = null

    private var selectedTranslate = EngineCatalog.TranslateProvider.AUTO
    private var selectedOcr = EngineCatalog.OcrProvider.AUTO

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)

        ViewCompat.setOnApplyWindowInsetsListener(b.settingsHeader) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(v.paddingLeft, bars.top + 10, v.paddingRight, v.paddingBottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(b.scrollRoot) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, nav.bottom)
            insets
        }

        try {
            loadAll()
        } catch (e: Throwable) {
            android.util.Log.e("SettingsActivity", "loadAll failed", e)
            Toast.makeText(this, "初始化异常：${e.message}", Toast.LENGTH_LONG).show()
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
        // 账户（唯一数据源）
        accountList.clear()
        accountList.addAll(prefs.accounts())
        rotation = prefs.rotationPolicy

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
        b.editAutoRetryRounds.setText(a.autoRetryRounds.toString())
        b.editOutputClarity.setText(a.maxShortSide.toString())
        b.editMinRenderSize.setText(a.minRenderTextSize.toString())
        b.checkBgExpand.isChecked = a.bgExpandWithText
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
        b.checkAllowCleartext.isChecked = a.allowCleartextHttp

        // 外观
        b.checkVertical.isChecked = a.verticalOutput
        b.checkSfx.isChecked = a.translateSfx
        b.editMinFont.setText(a.minFontSize.toString())
        b.editMaxFont.setText(a.maxFontSize.toString())
        b.editPadding.setText(a.textPadding.toString())

        b.textVersionInfo.text = "当前版本 v${BuildConfig.VERSION_NAME}"
        b.textManualUrl.text = manualUrls().firstOrNull().orEmpty()

        b.btnRotation.text = rotation.display
        b.textRotationDesc.text = rotation.desc
        renderAccounts()
    }

    // ============================================================
    // 账户列表（唯一数据源）
    // ============================================================

    private fun newAccountId(): String =
        "acc_" + System.currentTimeMillis() + "_" + (1000..9999).random()

    private fun renderAccounts() {
        b.containerAccounts.removeAllViews()
        b.textAccountCount.text = "${accountList.size} 个账户"

        if (accountList.isEmpty()) {
            val tv = android.widget.TextView(this).apply {
                text = "还没有账户。点下面「＋ 添加账户」开始配置。"
                textSize = 12f
                setTextColor(
                    androidx.core.content.ContextCompat.getColor(this@SettingsActivity, R.color.text_hint)
                )
                setPadding(0, 14, 0, 14)
            }
            b.containerAccounts.addView(tv)
            return
        }

        accountList.forEachIndexed { index, acc ->
            val item = com.mangavision.pro.databinding.ItemAccountBinding.inflate(
                layoutInflater, b.containerAccounts, false
            )
            val provider = prefs.allProviders().firstOrNull { it.id == acc.providerId }
            item.textAccIcon.text = iconForProvider(acc.providerId)
            item.textAccName.text = acc.label
            // 显示规范化后的真实请求地址，让用户看到后缀是自动补上的
            item.textAccModel.text = "${acc.model} · ${acc.resolvedEndpoint}"
            item.checkAccEnabled.isChecked = acc.enabled
            item.checkAccEnabled.setOnCheckedChangeListener { _, checked ->
                accountList[index] = acc.copy(enabled = checked)
                prefs.saveAccounts(accountList)
            }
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

    /** 添加/编辑账户 */
    private fun editAccountDialog(index: Int?) {
        val isNew = index == null
        val allProviders = prefs.allProviders()
        val init = if (isNew) {
            val p = allProviders.firstOrNull { it.id == "deepseek" } ?: allProviders.first()
            ApiAccount(
                id = newAccountId(),
                providerId = p.id,
                name = "",
                endpoint = p.endpoint,
                apiKey = "",
                model = p.defaultModel
            )
        } else accountList[index!!]

        var workingProvider = allProviders.firstOrNull { it.id == init.providerId }
            ?: allProviders.first()

        val binding = com.mangavision.pro.databinding.DialogAccountBinding.inflate(layoutInflater)
        binding.btnDlgProvider.text = "${workingProvider.name}${if (workingProvider.custom) "（自定义）" else ""}"
        binding.editDlgName.setText(init.name)
        binding.editDlgEndpoint.setText(init.endpoint)
        binding.editDlgKey.setText(init.apiKey)
        binding.editDlgModel.setText(init.model)

        // 协议说明
        binding.textProtocol.text = "协议：兼容 OpenAI  ·  地址会自动补全 /chat/completions"

        binding.btnDlgProvider.setOnClickListener {
            val list = prefs.allProviders()
            PickerSheet.show(
                context = this,
                title = "选择服务商",
                subtitle = "共 ${list.size} 家（含你自定义的）",
                items = list.map {
                    PickerSheet.Item(
                        it.id,
                        it.name + if (it.custom) "（自定义）" else "",
                        it.note,
                        icon = iconForProvider(it.id)
                    )
                },
                selectedId = workingProvider.id
            ) { picked ->
                workingProvider = prefs.allProviders().first { it.id == picked.id }
                binding.btnDlgProvider.text =
                    "${workingProvider.name}${if (workingProvider.custom) "（自定义）" else ""}"
                binding.editDlgEndpoint.setText(
                    workingProvider.endpoint.ifBlank { "https://" }
                )
                binding.editDlgModel.setText(workingProvider.defaultModel)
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
                val rawEndpoint = binding.editDlgEndpoint.text?.toString()?.trim().orEmpty()
                val acc = init.copy(
                    providerId = workingProvider.id,
                    name = binding.editDlgName.text?.toString()?.trim().orEmpty(),
                    endpoint = rawEndpoint,
                    apiKey = binding.editDlgKey.text?.toString()?.trim().orEmpty(),
                    model = binding.editDlgModel.text?.toString()?.trim().orEmpty()
                )
                if (acc.endpoint.isBlank() || acc.model.isBlank()) {
                    Toast.makeText(this, "地址和模型名必填", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (workingProvider.needsKey && acc.apiKey.isBlank()) {
                    Toast.makeText(this, "该服务商需要 API Key", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                // 回写补全后的完整地址，避免每次请求都算
                val normalized = acc.copy(endpoint = acc.resolvedEndpoint)
                if (isNew) accountList.add(normalized) else accountList[index!!] = normalized
                prefs.saveAccounts(accountList)
                renderAccounts()
                Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 管理自定义服务商（增删） */
    private fun manageProviders() {
        val custom = prefs.customProviders()
        val names = custom.map { it.name }.toTypedArray()
        val opts = if (names.isEmpty()) {
            arrayOf("＋ 新建自定义服务商")
        } else {
            names + "＋ 新建自定义服务商"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("管理服务商")
            .setItems(opts) { _, which ->
                if (which == opts.size - 1) {
                    addCustomProviderDialog()
                } else {
                    // 删除该自定义服务商
                    val p = custom[which]
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("删除服务商「${p.name}」")
                        .setMessage("删除后，使用该服务商的账户需要重新选择服务商。")
                        .setPositiveButton("删除") { _, _ ->
                            prefs.saveCustomProviders(custom.filterNot { it.id == p.id })
                            Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 新建自定义服务商 */
    private fun addCustomProviderDialog() {
        val binding = com.mangavision.pro.databinding.DialogProviderBinding.inflate(layoutInflater)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("新建自定义服务商")
            .setMessage("任何兼容 OpenAI 协议的中转站都可以")
            .setView(binding.root)
            .setPositiveButton("保存") { _, _ ->
                val name = binding.editProvName.text?.toString()?.trim().orEmpty()
                val url = binding.editProvUrl.text?.toString()?.trim().orEmpty()
                val models = binding.editProvModels.text?.toString()?.trim().orEmpty()
                if (name.isBlank() || url.isBlank()) {
                    Toast.makeText(this, "名称和地址必填", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val list = prefs.customProviders().toMutableList()
                list.add(
                    LlmProviders.Provider(
                        id = "custom_" + System.currentTimeMillis(),
                        name = name,
                        endpoint = ApiAccount.normalizeEndpoint(url),
                        models = models.split(",", "，").map { it.trim() }.filter { it.isNotBlank() },
                        note = "用户自定义 · 兼容 OpenAI",
                        custom = true
                    )
                )
                prefs.saveCustomProviders(list)
                Toast.makeText(this, "已添加，可在「添加账户」里选择", Toast.LENGTH_SHORT).show()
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
            b.btnRotation.text = rotation.display
            b.textRotationDesc.text = rotation.desc
        }
    }

    // ============================================================
    // 图标
    // ============================================================

    private fun iconForProvider(id: String): String = when {
        id.startsWith("custom") -> "🔧"
        else -> when (id) {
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
    }

    private fun iconForRotation(p: RotationPolicy): String = when (p) {
        RotationPolicy.ROUND_ROBIN -> "🔄"
        RotationPolicy.FAILOVER -> "🛟"
        RotationPolicy.FASTEST -> "⚡"
    }

    private fun iconForTranslate(p: EngineCatalog.TranslateProvider): String = when (p) {
        EngineCatalog.TranslateProvider.AUTO -> "🔄"
        EngineCatalog.TranslateProvider.LLM_ONLY -> "🤖"
        EngineCatalog.TranslateProvider.GOOGLE_ONLY -> "🌐"
        EngineCatalog.TranslateProvider.EDGE_ONLY -> "🪟"
        EngineCatalog.TranslateProvider.OFFLINE -> "📴"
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

    // ============================================================
    // 事件
    // ============================================================

    private fun wireEvents() {
        b.btnBack.setOnClickListener { finish() }
        b.btnSaveTop.setOnClickListener { save() }
        b.chipModel.setOnClickListener { scrollTo("cardModel") }
        b.chipTranslate.setOnClickListener { scrollTo("cardTranslate") }
        b.chipOcr.setOnClickListener { scrollTo("cardOcr") }
        b.chipAdvanced.setOnClickListener { scrollTo("cardAdvanced") }
        b.chipAppearance.setOnClickListener { scrollTo("cardAppearance") }
        b.chipAbout.setOnClickListener { scrollTo("cardAbout") }

        b.btnAddAccount.setOnClickListener { editAccountDialog(null) }
        b.btnRotation.setOnClickListener { pickRotation() }
        b.btnManageProviders.setOnClickListener { manageProviders() }
        b.btnTestLlm.setOnClickListener { testAllAccounts() }

        b.btnTranslateProvider.setOnClickListener { pickTranslate() }
        b.btnOcrProvider.setOnClickListener { pickOcr() }

        b.btnPresetDefault.setOnClickListener { applyPreset(AdvancedConfig.DEFAULT) }
        b.btnPresetFast.setOnClickListener { applyPreset(AdvancedConfig.FAST) }
        b.btnPresetSafe.setOnClickListener { applyPreset(AdvancedConfig.SAFE) }

        b.btnTestSensitive.setOnClickListener { testSensitive() }
        b.btnDiagnose.setOnClickListener { diagnose() }
        b.btnTestGoogle.setOnClickListener { testFree("google") }
        b.btnTestEdge.setOnClickListener { testFree("edge") }

        b.btnSave.setOnClickListener { save() }
        b.btnCheckUpdate.setOnClickListener { checkUpdate() }
        b.btnCopyUrl.setOnClickListener { copyToClipboard(manualUrls().first()) }
        b.btnOpenUrl.setOnClickListener { openInBrowser(manualUrls().first()) }
        b.btnAllUrls.setOnClickListener { showManualUrlsDialog() }
    }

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
        b.scrollRoot.post {
            b.scrollRoot.smoothScrollTo(0, target.top - b.settingsHeader.height)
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
            updateTranslateLabel(items.first { it.id == picked.id })
        }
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
            updateOcrLabel(items.first { it.id == picked.id })
        }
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

    private fun applyPreset(a: AdvancedConfig) {
        b.editWholeRetries.setText(a.wholePageRetries.toString())
        b.editChunkRetries.setText(a.chunkRetries.toString())
        b.editSingleRetries.setText(a.singleRetries.toString())
        b.editAutoRetryRounds.setText(a.autoRetryRounds.toString())
        b.editOutputClarity.setText(a.maxShortSide.toString())
        b.editMinRenderSize.setText(a.minRenderTextSize.toString())
        b.checkBgExpand.isChecked = a.bgExpandWithText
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

    private fun collectAdvanced(): AdvancedConfig {
        val d = AdvancedConfig.DEFAULT
        return AdvancedConfig(
            wholePageRetries = intOf(b.editWholeRetries, d.wholePageRetries),
            chunkRetries = intOf(b.editChunkRetries, d.chunkRetries),
            singleRetries = intOf(b.editSingleRetries, d.singleRetries),
            autoRetryRounds = intOf(b.editAutoRetryRounds, d.autoRetryRounds),
            maxShortSide = intOf(b.editOutputClarity, d.maxShortSide),
            minRenderTextSize = intOf(b.editMinRenderSize, d.minRenderTextSize),
            bgExpandWithText = b.checkBgExpand.isChecked,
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
            allowCleartextHttp = b.checkAllowCleartext.isChecked,
            verticalOutput = b.checkVertical.isChecked,
            translateSfx = b.checkSfx.isChecked,
            minFontSize = floatOf(b.editMinFont, d.minFontSize),
            maxFontSize = floatOf(b.editMaxFont, d.maxFontSize),
            textPadding = floatOf(b.editPadding, d.textPadding)
        )
    }

    private fun save() {
        val adv = collectAdvanced()
        prefs.saveAdvanced(adv)
        prefs.saveAccounts(accountList)
        prefs.rotationPolicyId = rotation.id
        prefs.translateProviderId = selectedTranslate.id
        prefs.ocrProviderId = selectedOcr.id
        prefs.relayUrl = b.editRelay.text?.toString()?.trim() ?: ""
        prefs.ocrSpaceKey = b.editOcrKey.text?.toString()?.trim() ?: ""

        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    // ============================================================
    // 测试
    // ============================================================

    private fun buildCfg(): TranslateEngine.Config = TranslateEngine.Config(
        useLlm = true,
        provider = selectedTranslate,
        relayUrl = b.editRelay.text?.toString()?.trim() ?: "",
        adv = collectAdvanced(),
        accounts = accountList.toList(),
        rotation = rotation
    )

    private fun showResult(text: String) {
        b.textTestResult.visibility = View.VISIBLE
        b.textTestResult.text = text
    }

    /** 逐个测试所有账户，明确指出哪个账户不可用 */
    private fun testAllAccounts() {
        val accs = accountList.filter { it.enabled }
        if (accs.isEmpty()) {
            showResult("没有启用中的账户")
            return
        }
        b.btnTestLlm.isEnabled = false
        b.btnTestLlm.text = getString(R.string.testing)
        showResult("正在逐个测试 ${accs.size} 个账户…")

        lifecycleScope.launch {
            val sb = StringBuilder()
            for ((i, acc) in accs.withIndex()) {
                val r = withContext(Dispatchers.IO) {
                    TranslateEngine().probeLlm(
                        TranslateEngine.Config(
                            useLlm = true,
                            accounts = listOf(acc),
                            rotation = RotationPolicy.FAILOVER,
                            adv = collectAdvanced()
                        )
                    )
                }
                sb.append(if (r.success) "✅ " else "❌ ")
                sb.append("${i + 1}. ${acc.label}\n")
                sb.append("    ").append(acc.resolvedEndpoint).append("\n")
                sb.append("    ").append(acc.model).append("  ").append(r.latencyMs).append("ms")
                if (r.success) sb.append("\n    ").append(r.sample.take(40))
                else sb.append("\n    ").append(r.error)
                sb.append("\n")
                runOnUiThread { showResult(sb.toString()) }
            }
            b.btnTestLlm.isEnabled = true
            b.btnTestLlm.text = getString(R.string.btn_test_llm)
        }
    }

    private fun testSensitive() {
        b.btnTestSensitive.isEnabled = false
        showResult("敏感词测试中…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { TranslateEngine().probeSensitive(buildCfg()) }
            b.btnTestSensitive.isEnabled = true
            showResult(buildString {
                append(if (r.success) "✅ 可翻译敏感内容\n" else "❌ 被拒答\n")
                append("耗时 ").append(r.latencyMs).append("ms\n")
                append(if (r.success) r.sample else r.error)
            })
        }
    }

    private fun diagnose() {
        b.btnDiagnose.isEnabled = false
        showResult("诊断中，约 10~30 秒…")
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) { TranslateEngine().diagnose(buildCfg()) }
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
            when (val r = UpdateChecker.checkDetailed(BuildConfig.VERSION_NAME)) {
                is UpdateChecker.CheckOutcome.NewVersion -> {
                    b.btnCheckUpdate.isEnabled = true
                    b.btnCheckUpdate.text = getString(R.string.btn_check_update)
                    showUpdateDialog(r.info)
                }
                is UpdateChecker.CheckOutcome.UpToDate -> {
                    b.btnCheckUpdate.isEnabled = true
                    b.btnCheckUpdate.text = getString(R.string.btn_check_update)
                    Toast.makeText(this@SettingsActivity, "已是最新 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                }
                is UpdateChecker.CheckOutcome.Failed -> {
                    b.btnCheckUpdate.isEnabled = true
                    b.btnCheckUpdate.text = getString(R.string.btn_check_update)
                    androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("检查更新失败")
                        .setMessage("${r.reason}\n\n不影响使用，可用页面下方的手动下载地址。")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.ReleaseInfo) {
        androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
            .setTitle("发现新版本 v${info.versionName}")
            .setMessage(info.notes.take(500).ifBlank { "包含优化与修复" })
            .setPositiveButton("立即更新") { _, _ -> startApkDownload(info) }
            .setNeutralButton("手动下载地址") { _, _ -> showManualUrlsDialog() }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 与首页一致：多源流式下载 + 进度 + 安装，不跳浏览器 */
    private fun startApkDownload(info: UpdateChecker.ReleaseInfo) {
        downloadJob?.cancel()
        val fileName = "MangaVisionPro-${info.versionName}.apk"
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
            .setTitle("正在下载 v${info.versionName}")
            .setMessage("准备中…")
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> downloadJob?.cancel() }
            .create()
        dialog.show()
        downloadJob = lifecycleScope.launch {
            val result = com.mangavision.pro.update.ApkDownloader.download(
                context = this@SettingsActivity,
                version = info.versionName,
                fileName = fileName,
                onProgress = { done, total, source ->
                    runOnUiThread {
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        dialog.setMessage("$source\n$pct%  ${done / 1024 / 1024}MB / ${total / 1024 / 1024}MB")
                    }
                }
            )
            dialog.dismiss()
            when (result) {
                is com.mangavision.pro.update.ApkDownloader.Result.Success -> {
                    androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("下载完成")
                        .setMessage("来源：${result.sourceName}\n是否立即安装？")
                        .setPositiveButton("安装") { _, _ ->
                            com.mangavision.pro.update.ApkDownloader.install(this@SettingsActivity, result.file)
                        }
                        .setNegativeButton("稍后", null)
                        .show()
                }
                is com.mangavision.pro.update.ApkDownloader.Result.Failure -> {
                    androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("下载失败")
                        .setMessage("${result.message}\n\n已尝试 ${result.triedSources.size} 个源：\n${result.triedSources.joinToString("\n") { "· $it" }}\n\n可用页面下方手动地址下载。")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    /** 明文手动下载地址 */
    private fun manualUrls(): List<String> = UpdateChecker.manualDownloadUrls()

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("MangaVisionPro 下载地址", text))
        Toast.makeText(this, "地址已复制，可粘贴到浏览器", Toast.LENGTH_SHORT).show()
    }

    private fun openInBrowser(url: String) {
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "没有可用浏览器，请复制地址手动打开", Toast.LENGTH_SHORT).show()
        }
    }

    /** 显示所有手动下载地址（明文） */
    private fun showManualUrlsDialog() {
        val urls = manualUrls()
        val body = buildString {
            append("复制地址到浏览器打开即可下载最新版：\n\n")
            urls.forEachIndexed { i, u -> append("${i + 1}. $u\n\n") }
        }
        androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
            .setTitle("手动下载地址")
            .setMessage(body)
            .setNeutralButton("复制第一条") { _, _ -> copyToClipboard(urls.first()) }
            .setPositiveButton("浏览器打开") { _, _ -> openInBrowser(urls.first()) }
            .setNegativeButton("关闭", null)
            .show()
    }
}
