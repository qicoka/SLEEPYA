package org.xmsleep.app.gdg

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File

/**
 * 郭德纲相声的外部存储位置：手机公共 Music 目录下的 SLEEPYA 子目录。
 * 多线程分块下载的临时文件在 /sdcard/Music/SLEEPYA/.parts/，
 * 整集完成后重命名为 /sdcard/Music/SLEEPYA/NNN.mp3，不再使用 App 私有目录存放音频文件。
 */
object GdgStorage {

    const val SUB_DIR = "SLEEPYA"
    const val PARTS_SUB_DIR = ".parts"
    private const val LIBRARY_VERSION = "3.5" // 音频库目录版本；升级后清除旧版本地 MP3
    private const val VERSION_MARKER = ".version"
    private const val CHUNKS_FORMAT = "32k" // 分块大小；改变后旧 .done 索引不兼容，需清空
    private const val FORMAT_MARKER = ".format"

    /** /sdcard/Music/SLEEPYA */
    fun downloadsDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), SUB_DIR)

    /** /sdcard/Music/SLEEPYA/.parts */
    fun partsDir(): File = File(downloadsDir(), PARTS_SUB_DIR)

    /** 音频库版本升级后丢弃旧版本地 MP3 与未完成分块，避免残留已抹除的唱曲段落 */
    fun ensureLibraryVersion() {
        runCatching {
            val root = downloadsDir()
            if (!root.isDirectory) return
            val marker = File(root, VERSION_MARKER)
            if (!marker.isFile || marker.readText().trim() != LIBRARY_VERSION) {
                root.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith(".mp3", ignoreCase = true) ||
                                f.name.endsWith(".part") || f.name.endsWith(".done"))) {
                        runCatching { f.delete() }
                    }
                }
                partsDir().listFiles()?.forEach { runCatching { it.delete() } }
                marker.writeText(LIBRARY_VERSION)
            }
            val fmt = File(partsDir(), FORMAT_MARKER)
            if (!fmt.isFile || fmt.readText().trim() != CHUNKS_FORMAT) {
                partsDir().listFiles()?.forEach { runCatching { it.delete() } }
                fmt.writeText(CHUNKS_FORMAT)
            }
        }
    }

    /** 当前设备是否具备写入公共 Music 目录的权限 */
    fun canWrite(context: Context): Boolean {
        val granted = when {
            Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT == 29 -> true // requestLegacyExternalStorage=true
            else -> ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
        if (!granted) return false
        val root = downloadsDir()
        return runCatching { root.exists() && root.canWrite() }.getOrDefault(false)
    }

    /** 尝试创建目录；返回是否可写 */
    fun ensureWritable(context: Context): Boolean {
        if (!canWrite(context)) return false
        return runCatching {
            val root = downloadsDir()
            root.mkdirs()
            partsDir().mkdirs()
            root.canWrite() && root.isDirectory
        }.getOrDefault(false)
    }

    /** Android 11+ 跳转「所有文件访问权限」设置页 */
    fun managePermissionIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }.getOrNull() ?: runCatching {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }.getOrNull()
    }
}
