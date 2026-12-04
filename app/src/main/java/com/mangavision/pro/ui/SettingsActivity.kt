package com.mangavision.pro.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.mangavision.pro.BuildConfig
import com.mangavision.pro.databinding.ActivitySettingsBinding
import com.mangavision.pro.update.UpdateChecker
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.launch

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
            v.setPadding(v.paddingLeft, bars.top, v.paddingRight, bars.bottom)
            insets
        }

        binding.editApiUrl.setText(prefs.llmUrl)
        binding.editApiKey.setText(prefs.llmKey)
        binding.editModel.setText(prefs.llmModel)
        binding.checkVertical.isChecked = prefs.verticalOutput
        binding.textVersionInfo.text = "当前版本 v${BuildConfig.VERSION_NAME}"

        binding.btnSave.setOnClickListener { save() }
        binding.btnCheckUpdate.setOnClickListener { checkUpdate() }
    }

    private fun save() {
        prefs.llmUrl = binding.editApiUrl.text?.toString()?.trim() ?: ""
        prefs.llmKey = binding.editApiKey.text?.toString()?.trim() ?: ""
        prefs.llmModel = binding.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
            ?: "deepseek-chat"
        prefs.verticalOutput = binding.checkVertical.isChecked
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }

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
                            "已开始下载，通知栏可查看进度",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
                            "下载启动失败",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .setNegativeButton("稍后", null)
                .show()
        }
    }
}
