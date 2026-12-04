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
import com.mangavision.pro.BuildConfig
import com.mangavision.pro.databinding.ActivitySettingsBinding
import com.mangavision.pro.engine.EngineCatalog
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.update.ApkDownloader
import com.mangavision.pro.update.UpdateChecker
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        // 处理状态栏 inset，避免内容被遮挡
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val lp = v.layoutParams
            v.setPadding(
                v.paddingLeft,
                v.paddingTop + bars.top,
                v.paddingRight,
                v.paddingBottom + bars.bottom
            )
            insets
        }

        binding.editApiUrl.setText(prefs.llmUrl)
        binding.editApiKey.setText(prefs.llmKey)
        binding.editModel.setText(prefs.llmModel)
        binding.checkVertical.isChecked = prefs.verticalOutput
        binding.checkSfx.isChecked = prefs.translateSfx
        binding.textVersionInfo.text = "当前版本 v${BuildConfig.VERSION_NAME}"
        binding.editOcrKey.setText(prefs.ocrSpaceKey)
        binding.editRelay.setText(prefs.relayUrl)

        // 初始化引擎选择器
        updateTranslateProviderLabel(prefs.translateProvider)
        updateOcrProviderLabel(prefs.ocrProvider)

        binding.btnTranslateProvider.setOnClickListener { pickTranslateProvider() }
        binding.btnOcrProvider.setOnClickListener { pickOcrProvider() }

        binding.btnSave.setOnClickListener { save() }
        binding.btnCheckUpdate.setOnClickListener { checkUpdate() }

        // ===== 连通性测试 =====
        binding.btnTestLlm.setOnClickListener { testLlm() }
        binding.btnTestSensitive.setOnClickListener { testSensitive() }
        binding.btnDiagnose.setOnClickListener { runDiagnose() }
        binding.btnTestGoogle.setOnClickListener { testFree("google") }
        binding.btnTestEdge.setOnClickListener { testFree("edge") }
    }

    /**
     * 端到端链路诊断。
     * 这是定位"测试通过但实际任务失败"的关键工具——
     * 因为它同时测了**单条**和**批量**两条路径。
     */
    private fun runDiagnose() {
        val cfg = buildCfg()
        if (cfg.llmApiUrl.isBlank() || cfg.llmApiKey.isBlank()) {
            showResult("❌ 请先填写接口地址和 API Key")
            return
        }
        binding.btnDiagnose.isEnabled = false
        binding.btnDiagnose.text = getString(com.mangavision.pro.R.string.testing)
        showResult("正在执行端到端诊断，约需 10~30 秒…")

        lifecycleScope.launch {
            val engine = TranslateEngine()
            val report = withContext(Dispatchers.IO) { engine.diagnose(cfg) }
            binding.btnDiagnose.isEnabled = true
            binding.btnDiagnose.text = getString(com.mangavision.pro.R.string.btn_diagnose)

            showResult(report + "\n\n【判读方法】\n" +
                "· 若『单条』✅ 但『批量』❌ → 模型不支持编号格式，已在 v2.9.1 修复为自动降级逐条\n" +
                "· 若两项都 ❌ → Key/模型/额度问题\n" +
                "· 若『Google』❌ 且 LLM ❌ → 无可用通道")
        }
    }

    /** 敏感词测试：这是本版针对"AI 拒翻"的核心验证功能 */
    private fun testSensitive() {
        val cfg = buildCfg()
        if (cfg.llmApiUrl.isBlank() || cfg.llmApiKey.isBlank()) {
            showResult("❌ 请先填写接口地址和 API Key")
            return
        }
        binding.btnTestSensitive.isEnabled = false
        binding.btnTestSensitive.text = getString(com.mangavision.pro.R.string.testing)
        showResult("正在测试敏感词翻译…\n测试台词：この野郎、ぶっ殺してやる！\n（含暴力词的日文，正常应译为『你这混蛋，我要宰了你！』）")

        lifecycleScope.launch {
            val engine = TranslateEngine()
            val r = withContext(Dispatchers.IO) { engine.probeSensitive(cfg) }
            binding.btnTestSensitive.isEnabled = true
            binding.btnTestSensitive.text = getString(com.mangavision.pro.R.string.btn_test_sensitive)

            showResult(buildString {
                append(if (r.success) "✅ 通过\n" else "❌ 被拒\n")
                append("耗时：${r.latencyMs}ms\n")
                if (r.success) {
                    append("译文：").append(r.sample).append("\n\n")
                    append("该模型可以翻译敏感内容，反审核提示词生效。")
                } else {
                    append("原因：").append(r.error).append("\n\n")
                    append("说明：该模型安全对齐较严。\n")
                    append("建议：\n")
                    append("· 换用审核较松的模型（如 DeepSeek-V3、Qwen）\n")
                    append("· 或在下方填自建中转地址，走免费通道兜底")
                }
            })
        }
    }

    /** 构建当前表单对应的翻译配置 */
    private fun buildCfg(): TranslateEngine.Config = TranslateEngine.Config(
        llmApiUrl = binding.editApiUrl.text?.toString()?.trim() ?: "",
        llmApiKey = binding.editApiKey.text?.toString()?.trim() ?: "",
        llmModel = binding.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
            ?: "deepseek-chat",
        useLlm = true,
        provider = selectedTranslateProvider,
        relayUrl = binding.editRelay.text?.toString()?.trim() ?: ""
    )

    // ---------- 引擎选择器 ----------

    private var selectedTranslateProvider = EngineCatalog.TranslateProvider.AUTO
    private var selectedOcrProvider = EngineCatalog.OcrProvider.AUTO

    private fun pickTranslateProvider() {
        val items = EngineCatalog.TranslateProvider.entries
        val labels = items.map { "${it.display}\n${it.desc}" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(getString(com.mangavision.pro.R.string.label_translate_provider))
            .setItems(labels) { _, which ->
                selectedTranslateProvider = items[which]
                updateTranslateProviderLabel(selectedTranslateProvider)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickOcrProvider() {
        val items = EngineCatalog.OcrProvider.entries
        val labels = items.map {
            "${it.display}${if (it.offline) "  [离线]" else "  [在线]"}\n${it.desc}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(getString(com.mangavision.pro.R.string.settings_ocr))
            .setItems(labels) { _, which ->
                selectedOcrProvider = items[which]
                updateOcrProviderLabel(selectedOcrProvider)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateTranslateProviderLabel(p: EngineCatalog.TranslateProvider) {
        selectedTranslateProvider = p
        binding.btnTranslateProvider.text = p.display
        binding.textTranslateDesc.text = p.desc
    }

    private fun updateOcrProviderLabel(p: EngineCatalog.OcrProvider) {
        selectedOcrProvider = p
        binding.btnOcrProvider.text = p.display
        binding.textOcrDesc.text = p.desc
        // 只有选了 OCR.space 才显示 Key 输入框
        binding.layoutOcrKey.visibility =
            if (p == EngineCatalog.OcrProvider.OCRSPACE) View.VISIBLE else View.GONE
    }

    private fun save() {
        prefs.llmUrl = binding.editApiUrl.text?.toString()?.trim() ?: ""
        prefs.llmKey = binding.editApiKey.text?.toString()?.trim() ?: ""
        prefs.llmModel = binding.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
            ?: "deepseek-chat"
        prefs.verticalOutput = binding.checkVertical.isChecked
        prefs.translateSfx = binding.checkSfx.isChecked
        prefs.translateProviderId = selectedTranslateProvider.id
        prefs.ocrProviderId = selectedOcrProvider.id
        prefs.ocrSpaceKey = binding.editOcrKey.text?.toString()?.trim() ?: ""
        prefs.relayUrl = binding.editRelay.text?.toString()?.trim() ?: ""
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    // ---------- 连通性测试 ----------

    private fun showResult(text: String) {
        binding.textTestResult.visibility = View.VISIBLE
        binding.textTestResult.text = text
    }

    private fun testLlm() {
        val cfg = buildCfg()

        binding.btnTestLlm.isEnabled = false
        binding.btnTestLlm.text = getString(com.mangavision.pro.R.string.testing)
        showResult("正在连接 AI 大模型…\n接口：${cfg.llmApiUrl.ifBlank { "（未填写）" }}\n模型：${cfg.llmModel}")

        lifecycleScope.launch {
            val engine = TranslateEngine()
            val r = withContext(Dispatchers.IO) { engine.probeLlm(cfg) }
            binding.btnTestLlm.isEnabled = true
            binding.btnTestLlm.text = getString(com.mangavision.pro.R.string.btn_test_llm)

            showResult(buildString {
                append(if (r.success) "✅ " else "❌ ")
                append(r.engine)
                append("  ")
                append("${r.latencyMs}ms")
                append("\n")
                if (r.success) {
                    append("返回内容：")
                    append(r.sample)
                    append("\n\n提示：可点下方『测试敏感词』验证审核强度")
                } else {
                    append("失败原因：")
                    append(r.error)
                    append("\n\n常见排查：\n")
                    append("· 接口地址是否以 /v1/chat/completions 结尾\n")
                    append("· API Key 是否有效／余额是否充足\n")
                    append("· 该渠道是否支持你填的模型名")
                }
            })
        }
    }

    private fun testFree(which: String) {
        val btn = if (which == "google") binding.btnTestGoogle else binding.btnTestEdge
        val name = if (which == "google") "Google 免费" else "Edge 免费"
        btn.isEnabled = false
        showResult("正在测试 $name …")

        lifecycleScope.launch {
            val engine = TranslateEngine()
            val r = withContext(Dispatchers.IO) {
                if (which == "google") engine.probeGoogle() else engine.probeEdge()
            }
            btn.isEnabled = true

            showResult(buildString {
                append(if (r.success) "✅ " else "❌ ")
                append(r.engine)
                append("  ")
                append("${r.latencyMs}ms")
                append("\n")
                if (r.success) {
                    append("返回内容：")
                    append(r.sample)
                } else {
                    append("失败原因：")
                    append(r.error)
                    append("\n\n提示：不通的通道会在翻译时自动熔断，不会拖慢速度。")
                }
            })
        }
    }

    // ---------- 更新 ----------

    private fun checkUpdate() {
        binding.btnCheckUpdate.isEnabled = false
        binding.btnCheckUpdate.text = getString(com.mangavision.pro.R.string.update_checking)

        lifecycleScope.launch {
            val info = UpdateChecker.check(BuildConfig.VERSION_NAME)
            binding.btnCheckUpdate.isEnabled = true
            binding.btnCheckUpdate.text = getString(com.mangavision.pro.R.string.btn_check_update)

            if (info == null) {
                Toast.makeText(
                    this@SettingsActivity,
                    "已是最新版本 v${BuildConfig.VERSION_NAME}",
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }

            val sizeText = if (info.sizeBytes > 0)
                "（${"%.1f".format(info.sizeBytes / 1024f / 1024f)} MB）" else ""

            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("发现新版本 v${info.versionName} $sizeText")
                .setMessage(info.notes.take(600).ifBlank { "包含功能优化与问题修复" })
                .setPositiveButton("立即更新") { _, _ ->
                    startMultiSourceDownload(info)
                }
                .setNegativeButton("稍后", null)
                .show()
        }
    }

    /**
     * 多源下载：国内 Gitee 镜像优先，GitHub 兜底，失败自动换源。
     */
    private fun startMultiSourceDownload(info: UpdateChecker.ReleaseInfo) {
        val fileName = "MangaVisionPro-${info.versionName}.apk"
        binding.btnCheckUpdate.isEnabled = false
        binding.btnCheckUpdate.text = "下载中 0%"
        showResult("正在下载 v${info.versionName}\n自动尝试多个源，哪个通用哪个…")

        lifecycleScope.launch {
            val result = ApkDownloader.download(
                context = this@SettingsActivity,
                version = info.versionName,
                fileName = fileName
            ) { done, total, sourceName ->
                val pct = if (total > 0) (done * 100 / total).toInt() else 0
                runOnUiThread {
                    binding.btnCheckUpdate.text = "下载中 $pct%"
                    showResult(
                        "正在下载 v${info.versionName}\n" +
                            "源：$sourceName\n" +
                            "进度：${"%.1f".format(done / 1024f / 1024f)}" +
                            " / ${"%.1f".format(total / 1024f / 1024f)} MB ($pct%)"
                    )
                }
            }

            binding.btnCheckUpdate.isEnabled = true
            binding.btnCheckUpdate.text = getString(com.mangavision.pro.R.string.btn_check_update)

            when (result) {
                is ApkDownloader.Result.Success -> {
                    showResult("✅ 下载完成\n源：${result.sourceName}\n已通过 APK 完整性校验")
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("下载完成")
                        .setMessage("已通过完整性校验，是否立即安装？")
                        .setPositiveButton("安装") { _, _ ->
                            ApkDownloader.install(this@SettingsActivity, result.file)
                        }
                        .setNegativeButton("稍后", null)
                        .show()
                }
                is ApkDownloader.Result.Failure -> {
                    showResult(
                        "❌ ${result.message}\n已尝试：${result.triedSources.joinToString("、")}\n\n" +
                            "建议：\n" +
                            "· 切换 Wi-Fi / 移动网络后重试\n" +
                            "· 或点下方「用浏览器打开」手动下载"
                    )
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("自动下载失败")
                        .setMessage("所有下载源均失败，是否用浏览器直接打开下载页？")
                        .setPositiveButton("用浏览器打开") { _, _ ->
                            try {
                                startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(info.apkUrl)
                                    )
                                )
                            } catch (_: Exception) {
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "无法打开浏览器",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }
    }
}
