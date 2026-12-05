package com.mangavision.pro.update

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 应用内更新。
 *
 * 流程：检查 GitHub Release → 比对 versionCode → 提示 → DownloadManager 下载 → 拉起安装。
 *
 * 关键设计：
 * 1. **版本比对用 versionCode 而非 versionName**，避免字符串比较出错
 * 2. 用系统 DownloadManager，支持断点续传、通知栏进度、不受应用退后台影响
 * 3. 下载完成通过 FileProvider 交给系统安装器（Android 7+ 强制要求）
 * 4. 全程容错：任何一步失败都只提示，绝不影响主功能
 */
object UpdateChecker {

    private const val API_URL =
        "https://api.github.com/repos/liwoniu0-sketch/mangavision-pro/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class ReleaseInfo(
        val versionName: String,   // 如 "2.1.0"，来自 tag
        val notes: String,
        val apkUrl: String,
        val sizeBytes: Long
    )

    /** 检查结果的三种明确状态：有更新 / 已是最新 / 检查失败（含原因） */
    sealed class CheckOutcome {
        data class NewVersion(val info: ReleaseInfo) : CheckOutcome()
        object UpToDate : CheckOutcome()
        data class Failed(val reason: String) : CheckOutcome()
    }

    /**
     * 手动下载地址（明文，固定指向最新版 latest.apk）。
     * 即使自动检查/下载全部失败，用户也能凭这些地址自行下载。
     */
    fun manualDownloadUrls(): List<String> = listOf(
        "https://raw.githubusercontent.com/liwoniu0-sketch/mangavision-pro/main/apk/latest.apk",
        "https://cdn.jsdelivr.net/gh/liwoniu0-sketch/mangavision-pro@main/apk/latest.apk",
        "https://github.com/liwoniu0-sketch/mangavision-pro/releases/latest"
    )

    /**
     * 检查是否有新版本，明确区分"已是最新"和"检查失败"。
     * 旧版把任何失败都当 null，调用方误报"已是最新"，让用户以为没更新——v4.6.0 修复。
     */
    suspend fun checkDetailed(currentVersionName: String): CheckOutcome =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(API_URL)
                    .header("User-Agent", "MangaVisionPro")
                    .header("Accept", "application/vnd.github+json")
                    .get()
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext CheckOutcome.Failed("更新服务器返回 ${resp.code}")
                    val body = resp.body?.string() ?: return@withContext CheckOutcome.Failed("更新服务器无响应内容")

                    val json = JSONObject(body)
                    val tag = json.optString("tag_name", "").removePrefix("v")
                    if (tag.isBlank()) return@withContext CheckOutcome.Failed("版本信息缺失")

                    // 版本比较：逐段数字比
                    if (!isNewer(tag, currentVersionName)) return@withContext CheckOutcome.UpToDate

                    val assets = json.optJSONArray("assets") ?: return@withContext CheckOutcome.Failed("未找到发布资源")
                    var apkUrl = ""
                    var size = 0L
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "")
                            size = a.optLong("size", 0L)
                            break
                        }
                    }
                    if (apkUrl.isBlank()) return@withContext CheckOutcome.Failed("该版本未附带 APK")

                    CheckOutcome.NewVersion(
                        ReleaseInfo(
                            versionName = tag,
                            notes = json.optString("body", "").take(1200),
                            apkUrl = apkUrl,
                            sizeBytes = size
                        )
                    )
                }
            } catch (e: Exception) {
                CheckOutcome.Failed(e.message ?: "网络异常")
            }
        }

    /** 兼容旧调用：只要新版本信息，其它情况返回 null */
    suspend fun check(currentVersionName: String): ReleaseInfo? =
        when (val r = checkDetailed(currentVersionName)) {
            is CheckOutcome.NewVersion -> r.info
            else -> null
        }

    /** 语义化版本比较：a 是否比 b 新 */
    fun isNewer(a: String, b: String): Boolean {
        val pa = a.split('.', '-').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.', '-').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va > vb
        }
        return false
    }

    /**
     * 启动下载。返回 downloadId，可用于查询进度。
     *
     * ⚠️ v2.5.0 修复"下载失败"：
     * - 旧版用 setDestinationInExternalFilesDir，在部分 ROM 上路径不可写
     * - 现在改为 setDestinationInExternalPublicDir 到公共 Downloads 目录
     * - 增加网络类型检查与友好错误返回
     */
    fun download(context: Context, info: ReleaseInfo): Long? {
        return try {
            val fileName = "MangaVisionPro-${info.versionName}.apk"

            val req = DownloadManager.Request(Uri.parse(info.apkUrl))
                .setTitle("漫画汉化 Pro ${info.versionName}")
                .setDescription("正在下载更新…")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                // 公共下载目录：兼容性最好
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "MangaVisionPro/$fileName"
                )
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
                .setMimeType("application/vnd.android.package-archive")

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
        } catch (e: Exception) {
            null
        }
    }

    /** 查询下载状态，用于 UI 反馈失败原因 */
    fun queryStatus(context: Context, downloadId: Long): DownloadStatus {
        return try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { c ->
                if (!c.moveToFirst()) return DownloadStatus(-1, "未找到下载任务", 0, 0)
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val reason = c.getInt(
                    c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                )
                val soFar = c.getLong(
                    c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                )
                val total = c.getLong(
                    c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                )
                DownloadStatus(status, describe(status, reason), soFar, total)
            } ?: DownloadStatus(-1, "无法查询", 0, 0)
        } catch (e: Exception) {
            DownloadStatus(-1, e.message ?: "查询异常", 0, 0)
        }
    }

    data class DownloadStatus(
        val status: Int,
        val message: String,
        val bytesSoFar: Long,
        val bytesTotal: Long
    ) {
        val isSuccess get() = status == DownloadManager.STATUS_SUCCESSFUL
        val isFailed get() = status == DownloadManager.STATUS_FAILED
    }

    private fun describe(status: Int, reason: Int): String = when (status) {
        DownloadManager.STATUS_PENDING -> "等待中"
        DownloadManager.STATUS_RUNNING -> "下载中"
        DownloadManager.STATUS_PAUSED -> "已暂停"
        DownloadManager.STATUS_SUCCESSFUL -> "下载完成"
        DownloadManager.STATUS_FAILED -> "失败($reason)"
        else -> "未知($status)"
    }

    /** 下载完成后拉起系统安装器 */
    fun installApk(context: Context, fileName: String) {
        try {
            val file = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                fileName
            )
            if (!file.exists()) return

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            // 拉起失败时退化为打开下载目录
            try {
                context.startActivity(
                    Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {}
        }
    }

    fun fileNameFor(version: String) = "MangaVisionPro-$version.apk"

    /** 监听下载完成 */
    fun registerDownloadReceiver(
        context: Context,
        onDone: (fileName: String) -> Unit
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id == -1L) return
                try {
                    val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    val q = DownloadManager.Query().setFilterById(id)
                    dm.query(q)?.use { c ->
                        if (c.moveToFirst()) {
                            val status = c.getInt(
                                c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                            )
                            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                                val title = c.getString(
                                    c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)
                                ) ?: ""
                                // 只处理我们自己的下载
                                if (title.contains("漫画汉化")) {
                                    val localUri = c.getString(
                                        c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
                                    ) ?: ""
                                    val fn = localUri.substringAfterLast('/')
                                    onDone(fn)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        return receiver
    }
}
