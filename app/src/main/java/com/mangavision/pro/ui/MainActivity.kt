package com.mangavision.pro.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.mangavision.pro.databinding.ActivityMainBinding
import com.mangavision.pro.engine.Eraser
import com.mangavision.pro.engine.MlKitOcrEngine
import com.mangavision.pro.engine.PipelineOrchestrator
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.engine.Typesetter
import com.mangavision.pro.util.BitmapLoader
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var orchestrator: PipelineOrchestrator

    private var originalBitmap: Bitmap? = null
    private var translatedBitmap: Bitmap? = null
    private var showingTranslated = false
    private var busy = false

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) loadImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 引擎初始化
        orchestrator = PipelineOrchestrator(
            context = this,
            ocrEngine = MlKitOcrEngine(this),
            translator = TranslateEngine(),
            eraser = Eraser(),
            typesetter = Typesetter()
        )

        binding.btnPick.setOnClickListener { pickImage.launch("image/*") }
        binding.btnTranslate.setOnClickListener { startTranslate() }
        binding.btnToggle.setOnClickListener { toggleView() }
        binding.btnExport.setOnClickListener { exportImage() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 处理外部分享进来的图片
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIntent(it) }
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND) {
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (uri != null) loadImage(uri)
        }
    }

    private fun loadImage(uri: Uri) {
        if (busy) return
        setBusy(true, "加载图片…")
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                BitmapLoader.loadSampled(this@MainActivity, uri)
            }
            setBusy(false, "就绪")
            if (bmp == null) {
                toast("图片加载失败，可能文件损坏或格式不支持")
                return@launch
            }
            originalBitmap?.recycleQuietly()
            translatedBitmap?.recycleQuietly()
            translatedBitmap = null
            originalBitmap = bmp
            showingTranslated = false

            binding.imageView.setImageBitmap(bmp)
            binding.textHint.visibility = View.GONE
            binding.btnToggle.isEnabled = false
            binding.btnExport.isEnabled = false
            binding.textStatus.text = "已加载 ${bmp.width}×${bmp.height}"
        }
    }

    private fun startTranslate() {
        val src = originalBitmap ?: run {
            toast("请先选择图片")
            return
        }
        if (busy) return

        setBusy(true, "处理中…")
        lifecycleScope.launch {
            val prefs = Prefs(this@MainActivity)
            val cfg = TranslateEngine.Config(
                targetIso = "zh-CN",
                llmApiUrl = prefs.llmUrl,
                llmApiKey = prefs.llmKey,
                llmModel = prefs.llmModel,
                useLlm = prefs.llmKey.isNotBlank() && prefs.llmUrl.isNotBlank()
            )
            val options = PipelineOrchestrator.Options(
                sourceLang = null,   // 自动探测语种
                translateConfig = cfg,
                style = Typesetter.Style(
                    allowVertical = prefs.verticalOutput
                )
            )

            val outcome = orchestrator.processPage(src, options) { stage ->
                runOnUiThread { binding.textStatus.text = stage }
            }

            setBusy(false, if (outcome.success) "完成" else "失败")

            if (!outcome.success) {
                toast("处理失败：${outcome.error ?: "未知错误"}")
                return@launch
            }

            val out = outcome.output
            if (out == null) {
                toast("生成结果为空")
                return@launch
            }

            translatedBitmap?.recycleQuietly()
            translatedBitmap = out
            showingTranslated = true

            binding.imageView.setImageBitmap(out)
            binding.btnToggle.isEnabled = true
            binding.btnExport.isEnabled = true
            binding.btnToggle.text = "原图"
            binding.textStatus.text =
                "完成 · 语种：${outcome.lang.display} · 识别 ${outcome.boxes.size} 处文字"
        }
    }

    private fun toggleView() {
        val orig = originalBitmap ?: return
        val trans = translatedBitmap ?: return
        showingTranslated = !showingTranslated
        binding.imageView.setImageBitmap(if (showingTranslated) trans else orig)
        binding.btnToggle.text = if (showingTranslated) "原图" else "译文"
    }

    private fun exportImage() {
        val bmp = translatedBitmap ?: run {
            toast("还没有译文可导出")
            return
        }
        setBusy(true, "导出中…")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                com.mangavision.pro.util.MediaExporter.saveToGallery(this@MainActivity, bmp, "mvp_${System.currentTimeMillis()}")
            }
            setBusy(false, "就绪")
            toast(if (ok) "已保存到相册" else "保存失败，请检查存储权限")
        }
    }

    private fun setBusy(b: Boolean, status: String) {
        busy = b
        binding.progressBar.visibility = if (b) View.VISIBLE else View.GONE
        binding.btnPick.isEnabled = !b
        binding.btnTranslate.isEnabled = !b
        binding.btnExport.isEnabled = !b && translatedBitmap != null
        binding.btnToggle.isEnabled = !b && translatedBitmap != null
        binding.textStatus.text = status
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun Bitmap?.recycleQuietly() {
        try { if (this != null && !this.isRecycled) this.recycle() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        orchestrator.close()
        originalBitmap?.recycleQuietly()
        translatedBitmap?.recycleQuietly()
    }
}
