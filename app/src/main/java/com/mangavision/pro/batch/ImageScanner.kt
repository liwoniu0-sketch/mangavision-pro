package com.mangavision.pro.batch

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile

/**
 * 图片源扫描器（基于 SAF）。
 *
 * 支持两种导入模式：
 * 1. **多选图片**：用户用 ACTION_OPEN_DOCUMENT + EXTRA_ALLOW_MULTIPLE 选若干张
 * 2. **文件夹**：用户用 ACTION_OPEN_DOCUMENT_TREE 选目录，递归扫描其内所有图片
 *
 * 关键设计：
 * - 递归扫描有**深度与数量上限**，防止用户误选根目录导致卡死
 * - 保留**相对路径**，导出时按同样结构重建目录树
 * - 排序采用自然序（02 < 10，而非字典序）
 */
object ImageScanner {

    /** 支持的图片扩展名 */
    private val IMAGE_EXT = setOf(
        "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif"
    )

    /** 递归深度上限 */
    private const val MAX_DEPTH = 8

    /** 单次扫描图片数上限（防止误选根目录） */
    private const val MAX_FILES = 2000

    /**
     * 一个待翻译的任务项。
     *
     * @param uri 源图片 URI
     * @param relativePath 相对输入根的路径（如 "第01话/001.jpg"），用于导出重建结构
     */
    data class Item(
        val uri: Uri,
        val displayName: String,
        val relativePath: String,
        val sizeBytes: Long = 0L
    )

    /** 扫描结果 */
    data class ScanResult(
        val items: List<Item>,
        val rootUri: Uri?,
        val rootName: String,
        val isFolder: Boolean,
        val skipped: Int = 0,
        val truncated: Boolean = false,
        /** 多文件夹批次：relativePath 已含源文件夹名前缀，按相对路径建子目录，不用单一 batchSubDir */
        val multiFolder: Boolean = false
    )

    /**
     * 递归扫描文件夹。
     *
     * @param treeUri 用户通过 ACTION_OPEN_DOCUMENT_TREE 授权的目录
     */
    fun scanFolder(context: Context, treeUri: Uri): ScanResult {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return ScanResult(emptyList(), null, "", true)

        val items = mutableListOf<Item>()
        var skipped = 0
        var truncated = false

        fun walk(dir: DocumentFile, prefix: String, depth: Int) {
            if (depth > MAX_DEPTH || truncated) return
            val children = try {
                dir.listFiles()
            } catch (e: Exception) {
                skipped++
                return
            }

            // 先按名称自然排序，保证图片顺序正确
            val sorted = children.sortedWith { a, b ->
                naturalCompare(a.name ?: "", b.name ?: "")
            }

            for (child in sorted) {
                if (truncated) return
                val name = child.name ?: continue
                // 跳过隐藏文件与系统目录
                if (name.startsWith(".")) { skipped++; continue }

                if (child.isDirectory) {
                    walk(child, if (prefix.isEmpty()) name else "$prefix/$name", depth + 1)
                } else if (child.isFile) {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in IMAGE_EXT) {
                        if (items.size >= MAX_FILES) {
                            truncated = true
                            return
                        }
                        items.add(
                            Item(
                                uri = child.uri,
                                displayName = name,
                                relativePath = if (prefix.isEmpty()) name else "$prefix/$name",
                                sizeBytes = child.length()
                            )
                        )
                    }
                    // 非图片文件静默跳过，不计入 skipped
                }
            }
        }

        walk(root, "", 0)

        return ScanResult(
            items = items,
            rootUri = treeUri,
            rootName = root.name ?: "已选文件夹",
            isFolder = true,
            skipped = skipped,
            truncated = truncated
        )
    }

    /**
     * 扫描多个文件夹：逐个复用 scanFolder，给每张图的 relativePath 前缀加"源文件夹名"，
     * 这样导出时 createOutputFile 按 relativePath 的目录结构自动为每个源文件夹建对应子目录，
     * 且同名图片不会互相覆盖。
     */
    fun scanFolders(context: Context, treeUris: List<Uri>): ScanResult {
        val all = mutableListOf<Item>()
        var skipped = 0
        var truncated = false
        val names = mutableSetOf<String>()
        for (uri in treeUris) {
            val one = scanFolder(context, uri)
            val baseName = one.rootName.replace(Regex("[/\\\\:*?\"<>|]"), "_").take(46).ifBlank { "文件夹" }
            var folderName = baseName
            var suffix = 2
            while (names.contains(folderName)) { folderName = baseName + "_" + suffix; suffix++ }
            names.add(folderName)
            for (src in one.items) {
                val prefixed = folderName + "/" + src.relativePath
                all.add(src.copy(relativePath = prefixed))
            }
            skipped += one.skipped
            if (one.truncated) truncated = true
        }
        return ScanResult(
            items = all,
            rootUri = null,
            rootName = "多文件夹(" + treeUris.size + ")",
            isFolder = true,
            skipped = skipped,
            truncated = truncated,
            multiFolder = true
        )
    }

    /**
     * 处理多选图片。
     *
     * @param uris 用户多选的图片 URI 列表
     */
    fun scanMultiple(context: Context, uris: List<Uri>): ScanResult {
        val items = uris.mapNotNull { uri ->
            val doc = DocumentFile.fromSingleUri(context, uri)
            val name = doc?.name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "image"
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty() && ext !in IMAGE_EXT) return@mapNotNull null
            Item(
                uri = uri,
                displayName = name,
                relativePath = name,
                sizeBytes = doc?.length() ?: 0L
            )
        }.sortedWith { a, b -> naturalCompare(a.displayName, b.displayName) }

        return ScanResult(
            items = items,
            rootUri = null,
            rootName = "已选图片",
            isFolder = false
        )
    }

    /**
     * 在目标目录下按相对路径创建子目录并写入文件。
     *
     * @param outRoot 用户选择的导出根目录（SAF tree）
     * @param relativePath 源文件相对路径，如 "第01话/001.jpg"
     * @return 新建文件的 URI，失败返回 null
     */
    fun createOutputFile(
        context: Context,
        outRoot: DocumentFile,
        relativePath: String,
        mimeType: String = "image/png",
        subDir: String = "",
        keepSubDirs: Boolean = false
    ): Uri? {
        return try {
            var dir = outRoot

            // 选文件夹批次：全部进入"时间_文件夹名"单一子目录。
            // 文件名用扁平化相对路径（第01话/001.jpg → 第01话_001.png），
            // 避免不同子目录的同名图片互相覆盖，同时保证单条重试可定位到同一文件。
            if (subDir.isNotBlank()) {
                val existing = dir.findFile(subDir)
                dir = when {
                    existing != null && existing.isDirectory -> existing
                    existing != null -> return null
                    else -> dir.createDirectory(subDir) ?: return null
                }
                if (keepSubDirs) {
                    // 多文件夹：relativePath 已含"源文件夹名/...",按 / 逐级建目录，
                    // 实现"每个导入文件夹对应一个导出子目录"
                    val segs = relativePath.split('/').filter { it.isNotEmpty() }
                    if (segs.isEmpty()) return null
                    for (i in 0 until segs.size - 1) {
                        val ex = dir.findFile(segs[i])
                        dir = when {
                            ex != null && ex.isDirectory -> ex
                            ex != null -> return null
                            else -> dir.createDirectory(segs[i]) ?: return null
                        }
                    }
                    val fileName = segs.last().substringBeforeLast('.') + ".png"
                    dir.findFile(fileName)?.delete()
                    return dir.createFile(mimeType, fileName)?.uri
                }
                val flatName = relativePath.replace('/', '_').substringBeforeLast('.') + ".png"
                dir.findFile(flatName)?.delete()
                return dir.createFile(mimeType, flatName)?.uri
            }

            // 多选图片：relativePath 本身即文件名，平铺在根目录
            val segments = relativePath.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return null

            for (i in 0 until segments.size - 1) {
                val seg = segments[i]
                val existing = dir.findFile(seg)
                dir = when {
                    existing != null && existing.isDirectory -> existing
                    existing != null -> return null  // 同名文件冲突，放弃
                    else -> dir.createDirectory(seg) ?: return null
                }
            }

            val fileName = segments.last().substringBeforeLast('.') + ".png"
            dir.findFile(fileName)?.delete()
            dir.createFile(mimeType, fileName)?.uri
        } catch (e: Exception) {
            null
        }
    }

    /** 供外部按相对目录批量建目录 */
    fun ensureDirectory(outRoot: DocumentFile, relativeDir: String): DocumentFile? {
        return try {
            var dir = outRoot
            val segs = relativeDir.split('/').filter { it.isNotEmpty() }
            for (seg in segs) {
                val existing = dir.findFile(seg)
                dir = when {
                    existing != null && existing.isDirectory -> existing
                    existing != null -> return null
                    else -> dir.createDirectory(seg) ?: return null
                }
            }
            dir
        } catch (e: Exception) { null }
    }

    /**
     * 自然排序比较：让 "2.jpg" 排在 "10.jpg" 之前。
     */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                // 提取完整数字段比较
                var ni = i
                while (ni < a.length && a[ni].isDigit()) ni++
                var nj = j
                while (nj < b.length && b[nj].isDigit()) nj++
                val na = a.substring(i, ni).trimStart('0').ifEmpty { "0" }
                val nb = b.substring(j, nj).trimStart('0').ifEmpty { "0" }
                val cmp = when {
                    na.length != nb.length -> na.length - nb.length
                    else -> na.compareTo(nb)
                }
                if (cmp != 0) return cmp
                i = ni; j = nj
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
