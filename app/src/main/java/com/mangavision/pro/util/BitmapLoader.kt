package com.mangavision.pro.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.InputStream

/**
 * 位图加载与内存控制。
 *
 * 这是防 OOM 的第一道防线：4000×6000 的扫描页 ARGB_8888 = 96MB，
 * 连续翻 3 页必崩。必须强制降采样。
 */
object BitmapLoader {

    /** 短边上限；2560 对 OCR 足够，内存约 40MB */
    const val DEFAULT_MAX_SHORT_SIDE = 2560

    /**
     * 从 Uri 加载降采样后的位图。
     */
    fun loadSampled(
        context: Context,
        uri: Uri,
        maxShortSide: Int = DEFAULT_MAX_SHORT_SIDE
    ): Bitmap? {
        return try {
            // 第一遍：只读尺寸
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

            val sample = calcSampleSize(opts.outWidth, opts.outHeight, maxShortSide)

            // 第二遍：真正解码
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 从字节数组加载降采样位图（用于压缩包内的图片）。
     */
    fun decodeSampled(bytes: ByteArray, maxShortSide: Int = DEFAULT_MAX_SHORT_SIDE): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return null

            val sample = calcSampleSize(opts.outWidth, opts.outHeight, maxShortSide)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    fun decodeSampled(stream: InputStream, maxShortSide: Int = DEFAULT_MAX_SHORT_SIDE): Bitmap? {
        return try {
            val bytes = stream.readBytes()
            decodeSampled(bytes, maxShortSide)
        } catch (e: Exception) { null }
    }

    /**
     * 计算 inSampleSize：必须是 2 的幂，保证 max(w,h)/sample <= maxShortSide。
     */
    private fun calcSampleSize(w: Int, h: Int, maxShortSide: Int): Int {
        var sample = 1
        var shortSide = minOf(w, h)
        while (shortSide / sample > maxShortSide) {
            sample *= 2
        }
        return sample
    }

    /** 估算位图内存占用（MB） */
    fun estimateMemMb(w: Int, h: Int): Float =
        (w.toLong() * h * 4 / 1024f / 1024f)
}
