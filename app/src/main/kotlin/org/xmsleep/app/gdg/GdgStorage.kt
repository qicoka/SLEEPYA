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
 * 完整 MP3 直接放在 /sdcard/Music/SLEEPYA/，流式缓存分片放在其 cache/ 子目录，
 * 不再使用 App 私有目录存放音频文件。
 */
object GdgStorage {

    const val SUB_DIR = "SLEEPYA"
    private const val CACHE_SUB_DIR = "cache"
    private const val CACHE_VERSION = "3.1" // 与音频库版本一致，升级后旧分片失效

    /** /sdcard/Music/SLEEPYA */
    fun downloadsDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), SUB_DIR)

    /** /sdcard/Music/SLEEPYA/cache/<baseUrl+版本哈希> */
    fun cacheDir(context: Context): File {
        val key = (GdgSourceConfig.getBaseUrl(context) + "|" + CACHE_VERSION)
            .hashCode().toUInt().toString(16)
        return File(File(downloadsDir(), CACHE_SUB_DIR), key)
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
            cacheDir(context).mkdirs()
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
