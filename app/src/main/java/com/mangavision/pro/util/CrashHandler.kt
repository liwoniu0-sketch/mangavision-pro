package com.mangavision.pro.util

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全局崩溃捕获。
 *
 * 目的：任何闪退都留一份可读的堆栈到应用外部目录，
 * 用户下次打开能直接看到原因，也便于定位修复。
 *
 * 记录位置：Android/data/<包名>/files/crash/last_crash.txt
 */
object CrashHandler {

    private const val DIR = "crash"
    private const val FILE = "last_crash.txt"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrash(app, thread, throwable)
            } catch (_: Exception) {
                // 写日志本身失败时绝不能再抛异常
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun writeCrash(context: Context, thread: Thread, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val stack = sw.toString()

        val sb = StringBuilder()
        sb.appendLine("=== 漫画汉化 Pro 崩溃报告 ===")
        sb.appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())}")
        sb.appendLine("版本: ${appVersion(context)}")
        sb.appendLine("机型: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("系统: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("线程: ${thread.name}")
        sb.appendLine()
        sb.appendLine(stack)

        val dir = File(context.getExternalFilesDir(null), DIR)
        if (!dir.exists()) dir.mkdirs()
        File(dir, FILE).writeText(sb.toString())
    }

    private fun appVersion(context: Context): String = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        pi.versionName ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }

    /** 读取上次崩溃报告（没有则返回 null） */
    fun readLast(context: Context): String? = try {
        val f = File(File(context.getExternalFilesDir(null), DIR), FILE)
        if (f.exists()) f.readText() else null
    } catch (e: Exception) {
        null
    }

    /** 清除崩溃报告（用户已查看） */
    fun clear(context: Context) {
        try {
            File(File(context.getExternalFilesDir(null), DIR), FILE).delete()
        } catch (_: Exception) {
        }
    }
}
