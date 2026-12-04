package com.mangavision.pro.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.mangavision.pro.databinding.ActivitySettingsBinding
import com.mangavision.pro.util.Prefs

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = Prefs(this)
        binding.editApiUrl.setText(prefs.llmUrl)
        binding.editApiKey.setText(prefs.llmKey)
        binding.editModel.setText(prefs.llmModel)

        binding.btnSave.setOnClickListener {
            prefs.llmUrl = binding.editApiUrl.text?.toString()?.trim() ?: ""
            prefs.llmKey = binding.editApiKey.text?.toString()?.trim() ?: ""
            prefs.llmModel = binding.editModel.text?.toString()?.trim()?.ifBlank { "deepseek-chat" }
                ?: "deepseek-chat"
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
