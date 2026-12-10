package com.mangavision.pro.batch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 批次快照持久化（断点续传）。
 *
 * BatchState 是纯内存单例，进程被杀后记录全丢。本模块把批次状态写盘，
 * 重进 App 时恢复未完成任务。每张处理完立即写一次；恢复时自动跳过
 * SUCCESS 项（图已在导出文件夹），只留未完成的供续传。
 *
 * 源图 Uri 在选图时已 takePersistableUriPermission，重启后仍可读。
 */
object BatchPersist {

    private const val FILE_NAME = "batch_snapshot.json"

    data class SavedItem(
        val uriString: String,
        val displayName: String,
        val relativePath: String,
        val state: BatchState.ItemStatus.State,
        val failKind: BatchState.FailKind,
        val message: String
    )

    data class Snapshot(
        val items: List<SavedItem>,
        val outputRootUri: String,
        val outputRootName: String,
        val batchSubDir: String,
        val batchId: Long,
        val multiFolder: Boolean = false
    )

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    /** 保存当前批次状态到磁盘 */
    fun save(context: Context) {
        try {
            val items = BatchState.items
            if (items.isEmpty()) return
            val savedItems = items.mapIndexed { i, it ->
                JSONObject().apply {
                    put("uri", BatchState.itemAt(i)?.uri?.toString().orEmpty())
                    put("name", it.name)
                    put("rel", it.relativePath)
                    put("state", it.state.name)
                    put("kind", it.failKind.name)
                    put("msg", it.message)
                }
            }
            val root = JSONObject().apply {
                put("items", JSONArray(savedItems))
                put("outUri", BatchState.outputRootUri?.toString().orEmpty())
                put("outName", BatchState.outputRootName)
                put("subDir", BatchState.batchSubDir)
                put("batchId", BatchState.batchId)
                put("multiFolder", BatchState.multiFolderBatch)
            }
            file(context).writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    /** 读取快照；自动清理 SUCCESS 项，只返回未完成项。无有效快照返回 null */
    fun loadPending(context: Context): Snapshot? {
        return try {
            val f = file(context)
            if (!f.exists()) return null
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return null
            val all = mutableListOf<SavedItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val stateName = o.optString("state", "PENDING")
                val state = runCatching { BatchState.ItemStatus.State.valueOf(stateName) }
                    .getOrDefault(BatchState.ItemStatus.State.PENDING)
                // 自动清理已完成：跳过 SUCCESS
                if (state == BatchState.ItemStatus.State.SUCCESS) continue
                val kind = runCatching { BatchState.FailKind.valueOf(o.optString("kind", "OTHER")) }
                    .getOrDefault(BatchState.FailKind.OTHER)
                all.add(
                    SavedItem(
                        uriString = o.optString("uri", ""),
                        displayName = o.optString("name", ""),
                        relativePath = o.optString("rel", ""),
                        state = state,
                        failKind = kind,
                        message = o.optString("msg", "")
                    )
                )
            }
            if (all.isEmpty()) { clear(context); return null }
            Snapshot(
                items = all,
                outputRootUri = root.optString("outUri", ""),
                outputRootName = root.optString("outName", ""),
                batchSubDir = root.optString("subDir", ""),
                batchId = root.optLong("batchId", 0L),
                multiFolder = root.optBoolean("multiFolder", false)
            )
        } catch (_: Exception) { null }
    }

    fun clear(context: Context) {
        try { file(context).delete() } catch (_: Exception) {}
    }
}