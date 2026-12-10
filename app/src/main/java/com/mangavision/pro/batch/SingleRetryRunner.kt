package com.mangavision.pro.batch

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.mangavision.pro.engine.Eraser
import com.mangavision.pro.engine.MlKitOcrEngine
import com.mangavision.pro.engine.PipelineOrchestrator
import com.mangavision.pro.engine.TranslateEngine
import com.mangavision.pro.engine.Typesetter
import com.mangavision.pro.util.BitmapLoader
import com.mangavision.pro.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 单条重试器。
 *
 * 场景：批量跑完后，个别任务失败。
 * 用户点任务项上的「重试」按钮，只重跑这一张，不用整个批次重来。
 *
 * 独立于 BatchService 运行：单张耗时短，直接在 Activity 的 lifecycleScope 里跑即可，
 * 不需要再拉一个前台服务。
 */
class SingleRetryRunner(private val context: Context) {

    data class Result(
        val success: Boolean,
        val message: String,
        val fileUri: Uri? = null
    )

    /**
     * 重跑第 index 项。
     *
     * @param index 在 BatchState.items 中的位置
     * @param onStage 阶段回调，用于 UI 显示
     */
    suspend fun retry(index: Int, onStage: ((String) -> Unit)? = null): Result =
        withContext(Dispatchers.IO) {

            val item = BatchState.itemAt(index)
                ?: return@withContext Result(false, "找不到源图片信息")

            val outRootUri = BatchState.outputRootUri
                ?: return@withContext Result(false, "未设置导出目录")

            val outRoot = DocumentFile.fromTreeUri(context, outRootUri)
                ?: return@withContext Result(false, "无法访问导出目录")

            // 标记为处理中
            BatchState.updateItem(index) {
                it.copy(state = BatchState.ItemStatus.State.RUNNING, message = "重试中…")
            }

            val prefs = Prefs(context)
            val adv = prefs.advanced()
            val provider = prefs.translateProvider

            val orchestrator = PipelineOrchestrator(
                context = context,
                ocrEngine = MlKitOcrEngine(context),
                translator = TranslateEngine(),
                eraser = Eraser(),
                typesetter = Typesetter()
            )

            try {
                val bmp = BitmapLoader.loadSampled(context, item.uri, adv.maxShortSide)
                    ?: run {
                        BatchState.updateItem(index) {
                            it.copy(
                                state = BatchState.ItemStatus.State.FAILED,
                                message = "图片加载失败"
                            )
                        }
                        return@withContext Result(false, "图片加载失败")
                    }

                val options = PipelineOrchestrator.Options(
                    sourceLang = null,
                    translateConfig = TranslateEngine.Config(
                        targetIso = "zh-CN",
                        useLlm = prefs.accounts().any { it.isValid },
                        provider = provider,
                        relayUrl = prefs.relayUrl,
                        adv = adv,
                        accounts = prefs.accounts(),
                        rotation = prefs.rotationPolicy
                    ),
                    style = Typesetter.Style(
                        allowVertical = adv.verticalOutput,
                        minTextSize = adv.minFontSize,
                        maxTextSize = adv.maxFontSize,
                        minRenderSize = adv.minRenderTextSize.toFloat(),
                        bgExpand = adv.bgExpandWithText,
                        padding = adv.textPadding
                    ),
                    ocrProvider = prefs.ocrProvider,
                    translateProvider = provider,
                    ocrSpaceKey = prefs.ocrSpaceKey,
                    translateSfx = adv.translateSfx
                )

                val outcome = orchestrator.processPage(bmp, options) { stage ->
                    onStage?.invoke(stage)
                }
                bmp.recycle()

                if (!outcome.success || outcome.output == null) {
                    val baseMsg = outcome.error ?: "处理失败"
                    val le = outcome.stats.lastError
                    val msg = if (le.isNotBlank() && !baseMsg.contains(le)) "$baseMsg｜$le" else baseMsg
                    BatchState.updateItem(index) {
                        it.copy(state = BatchState.ItemStatus.State.FAILED, message = msg)
                    }
                    return@withContext Result(false, msg)
                }

                // 写盘（覆盖旧文件）
                val outUri = ImageScanner.createOutputFile(
                    context, outRoot, item.relativePath,
                    subDir = BatchState.batchSubDir,
                    keepSubDirs = BatchState.multiFolderBatch
                )
                if (outUri == null) {
                    BatchState.updateItem(index) {
                        it.copy(state = BatchState.ItemStatus.State.FAILED, message = "写入失败")
                    }
                    outcome.output.recycle()
                    return@withContext Result(false, "写入失败")
                }

                val wrote = try {
                    context.contentResolver.openOutputStream(outUri)?.use { os ->
                        outcome.output.compress(
                            android.graphics.Bitmap.CompressFormat.PNG, 100, os
                        )
                        true
                    } ?: false
                } catch (e: Exception) {
                    false
                }
                outcome.output.recycle()

                if (!wrote) {
                    BatchState.updateItem(index) {
                        it.copy(state = BatchState.ItemStatus.State.FAILED, message = "保存失败")
                    }
                    return@withContext Result(false, "保存失败")
                }

                val s = outcome.stats
                val diag = "识别${s.detected} 块${s.blocks} 译${s.translated} 画${s.drawn} · " +
                    "OCR ${s.ocrMs}ms 翻译 ${s.translateMs}ms"
                BatchState.updateItem(index) {
                    it.copy(state = BatchState.ItemStatus.State.SUCCESS, message = diag)
                }
                Result(true, "重试成功", outUri)
            } catch (e: Exception) {
                BatchState.updateItem(index) {
                    it.copy(
                        state = BatchState.ItemStatus.State.FAILED,
                        message = e.message ?: "重试异常"
                    )
                }
                Result(false, e.message ?: "重试异常")
            } finally {
                runCatching { orchestrator.close() }
            }
        }
}
