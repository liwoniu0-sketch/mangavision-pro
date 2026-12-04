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
        binding.textVersionInfo.text = "当前版本 v${BuildConfig.VERSION_NAME}"
        binding.editOcrKey.setText(prefs.ocrSpaceKey)

        // 初始化引擎选择器
        updateTranslateProviderLabel(prefs.translateProvider)
        updateOcrProviderLabel(prefs.ocrProvider)

        binding.btnTranslateProvider.setOnClickListener { pickTranslateProvider() }
        binding.btnOcrProvider.setOnClickListener { pickOcrProvider() }

        binding.btnSave.setOnClickListener { save() }
        binding.btnCheckUpdate.setOnClickListener { checkUpdate() }

        // ===== 连通性测试 =====
        binding.btnTestLlm.setOnClickListener { testLlm() }
        binding.btnTestGoogle.setOnClickListener { testFree("google") }
        binding.btnTestEdge.setOnClickListener { testFree("edge") }
    }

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
        prefs.translateProviderId = selectedTranslateProvider.id
        prefs.ocrProviderId = selectedOcrProvider.id
        prefs.ocrSpaceKey = binding.editOcrKey.text?.toString()?.trim() ?: ""
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    // ---------- 连通性测试 ----------

    private fun showResult(text: String) {
        binding.textTestResult.visibility = View.VISIBLE
        binding.textTestResult.text = text
    }

    private fun testLlm() {
        val cfg = TranslateEngine.Config(
            llmApiUrl = binding.editApiUrl.text?.toString()?.trim() ?: "",
            llmApiKey = binding.editApiKey.text?.toString()?.trim() ?: "",
            llmModel = binding.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
                ?: "deepseek-chat",
            useLlm = true
        )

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
                    val id = UpdateChecker.download(this@SettingsActivity, info)
                    if (id != null) {
                        Toast.makeText(
                            this@SettingsActivity,
                            "已开始下载，请在通知栏查看进度",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        // DownloadManager 失败时回退到浏览器
                        Toast.makeText(
                            this@SettingsActivity,
                            "系统下载器不可用，改用浏览器下载",
                            Toast.LENGTH_SHORT
                        ).show()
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
                                "无法打开下载链接，请手动访问 Release 页面",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .setNegativeButton("稍后", null)
                .show()
        }
    }
}
