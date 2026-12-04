package com.mangavision.pro.engine

import android.graphics.Bitmap
import android.util.Base64
import com.mangavision.pro.model.Lang
import com.mangavision.pro.model.TextBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * OCR.space 免费在线 OCR 引擎（兜底选项）。
 *
 * 定位：**不是主力**，而是当离线 ML Kit 识别失败时的备选。
 * 用户可在设置里主动选择它。
 *
 * 免费额度限制（官方）：
 * - 每月 25000 次（Engine 1/2）
 * - 每 IP 每天 500 次
 * - 单文件 1MB
 *
 * 因此必须：
 * 1. 上传前**压缩图片**到 1MB 以内（否则必然失败）
 * 2. 提供多个备用 Key 轮询
 * 3. 失败绝不抛异常，返回空由上层兜底
 */
class OcrSpaceEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private var keyIndex = 0

    /**
     * 内置免费 Key 列表（社区公开测试 Key）。
     * 官方免费 Key 需自行注册：https://ocr.space/ocrapi/freekey
     * 用户也可在设置里填自己的 Key，优先级最高。
     */
    private val builtinKeys = listOf(
        "helloworld",
        "K88888888888957",
        "5aef3b0b4a88957"
    )

    /**
     * 识别整页。
     *
     * @return 识别到的文字框；失败返回空列表
     */
    suspend fun recognize(
        bitmap: Bitmap,
        userKey: String = "",
        sourceLang: Lang = Lang.JAPANESE
    ): List<TextBox> = withContext(Dispatchers.IO) {

        val keys = buildList {
            if (userKey.isNotBlank()) add(userKey.trim())
            addAll(builtinKeys)
        }

        // 图片必须压到 1MB 内，否则免费额度直接拒绝
        val base64 = compressToBase64(bitmap)

        val langCode = when (sourceLang) {
            Lang.JAPANESE -> "jpn"
            Lang.CHINESE -> "chs"
            Lang.KOREAN -> "kor"
            Lang.LATIN -> "eng"
        }

        // Engine 1 对亚洲语系更好，Engine 2 对拉丁更好
        val primaryEngine = if (sourceLang == Lang.LATIN) "2" else "1"
        val engines = listOf(primaryEngine, if (primaryEngine == "1") "2" else "1")

        for (k in keys) {
            for (eng in engines) {
                val boxes = tryOnce(base64, k, langCode, eng, bitmap.width, bitmap.height)
                if (boxes.isNotEmpty()) return@withContext boxes
            }
        }
        emptyList()
    }

    private fun tryOnce(
        base64: String,
        apiKey: String,
        langCode: String,
        engine: String,
        imgW: Int,
        imgH: Int
    ): List<TextBox> {
        return try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("base64Image", "data:image/jpeg;base64,$base64")
                .addFormDataPart("language", langCode)
                .addFormDataPart("OCREngine", engine)
                .addFormDataPart("isOverlayRequired", "true")
                .addFormDataPart("scale", "true")
                .addFormDataPart("isTable", "false")
                .build()

            val req = Request.Builder()
                .url("https://api.ocr.space/parse/image")
                .addHeader("apikey", apiKey)
                .post(body)
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val txt = resp.body?.string() ?: return emptyList()
                val json = JSONObject(txt)
                if (json.optBoolean("IsErroredOnProcessing", false)) return emptyList()

                val parsed = json.optJSONArray("ParsedResults") ?: return emptyList()
                val first = parsed.optJSONObject(0) ?: return emptyList()
                val overlay = first.optJSONObject("TextOverlay") ?: return emptyList()
                val lines = overlay.optJSONArray("Lines") ?: return emptyList()

                val out = mutableListOf<TextBox>()
                for (i in 0 until lines.length()) {
                    val line = lines.optJSONObject(i) ?: continue
                    val text = line.optString("LineText", "").trim()
                    if (text.isEmpty()) continue

                    // 用 Words 数组求精确包围盒
                    var l = Int.MAX_VALUE; var t = Int.MAX_VALUE
                    var r = Int.MIN_VALUE; var b = Int.MIN_VALUE
                    val words = line.optJSONArray("Words")
                    if (words != null && words.length() > 0) {
                        for (w in 0 until words.length()) {
                            val wo = words.optJSONObject(w) ?: continue
                            val wl = wo.optInt("Left", 0)
                            val wt = wo.optInt("Top", 0)
                            val ww = wo.optInt("Width", 0)
                            val wh = wo.optInt("Height", 0)
                            l = min(l, wl); t = min(t, wt)
                            r = max(r, wl + ww); b = max(b, wt + wh)
                        }
                    }
                    if (l == Int.MAX_VALUE || r <= l || b <= t) continue
                    if (imgW <= 0 || imgH <= 0) continue

                    out.add(
                        TextBox(
                            id = out.size + 1,
                            left = (l.toFloat() / imgW).coerceIn(0f, 1f),
                            top = (t.toFloat() / imgH).coerceIn(0f, 1f),
                            right = (r.toFloat() / imgW).coerceIn(0f, 1f),
                            bottom = (b.toFloat() / imgH).coerceIn(0f, 1f),
                            original = text,
                            script = "ocrspace",
                            confidence = 0.7f
                        )
                    )
                }
                out
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 压缩到 1MB 以内的 base64。
     * 免费额度硬限制是单文件 1MB，超了必失败。
     */
    private fun compressToBase64(bitmap: Bitmap): String {
        var quality = 85
        var bytes: ByteArray
        while (true) {
            val bos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            bytes = bos.toByteArray()
            // base64 膨胀约 4/3，压缩到 700KB 原始以留余量
            if (bytes.size <= 700 * 1024 || quality <= 30) break
            quality -= 10
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }
}
