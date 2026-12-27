package org.xmsleep.app.gdg

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.xmsleep.app.utils.Logger
import java.net.URI
import java.security.KeyStore

/**
 * 郭德纲相声数据源配置。
 *
 * baseUrl 指向用户自建目录中存放 catalog.json 与编号 MP3 的位置，
 * APK 不内置任何个人私有仓库地址；私有仓库所需的 GitHub PAT
 * 存于 EncryptedSharedPreferences，避免明文落盘。
 */
object GdgSourceConfig {
    const val DEFAULT_BASE_URL = ""

    private const val TAG = "GdgSourceConfig"
    private const val PREF_NAME = "gdg_source_prefs"
    private const val KEY_BASE_URL = "gdg_mp3_base_url"
    private const val KEY_TOKEN = "gdg_github_token"

    @Volatile
    private var cachedBaseUrl: String? = null

    @Volatile
    private var cachedToken: String? = null

    /** 在后台线程预热加密配置，避免主线程点击播放时被 Keystore Binder 阻塞导致 ANR */
    fun preload(context: Context) {
        try {
            val prefs = securePrefs(context)
            cachedBaseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
            cachedToken = prefs.getString(KEY_TOKEN, "") ?: ""
        } catch (e: Exception) {
            Logger.w(TAG, "预热加密配置失败: ${e.message}")
        }
    }

    private fun masterKey(context: Context): MasterKey =
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()

    private fun createSecurePrefs(context: Context): SharedPreferences =
        EncryptedSharedPreferences.create(
            context,
            PREF_NAME,
            masterKey(context),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

    /**
     * 系统升级或锁屏凭据变化可能使 Android Keystore 主密钥失效，
     * 此时删除损坏的加密配置并重建，避免点击按钮抛异常。
     */
    private fun securePrefs(context: Context): SharedPreferences = try {
        createSecurePrefs(context)
    } catch (e: Exception) {
        Logger.w(TAG, "加密配置不可用，重建: ${e.message}")
        runCatching { context.deleteSharedPreferences(PREF_NAME) }
        try {
            createSecurePrefs(context)
        } catch (e2: Exception) {
            Logger.w(TAG, "重建仍失败，清除 Keystore 主密钥: ${e2.message}")
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                }
            }
            createSecurePrefs(context)
        }
    }

    /** 未保存过时为空，由用户在设置页填写自己的 MP3 目录地址 */
    fun getBaseUrl(context: Context): String =
        cachedBaseUrl ?: (securePrefs(context).getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)

    fun getToken(context: Context): String =
        cachedToken ?: (securePrefs(context).getString(KEY_TOKEN, "") ?: "")

    fun save(context: Context, baseUrl: String, token: String) {
        val norm = normalizedBaseUrl(baseUrl)
        val trimmed = token.trim()
        securePrefs(context).edit()
            .putString(KEY_BASE_URL, norm)
            .putString(KEY_TOKEN, trimmed)
            .apply()
        cachedBaseUrl = norm
        cachedToken = trimmed
    }

    fun reset(context: Context) {
        securePrefs(context).edit()
            .putString(KEY_BASE_URL, DEFAULT_BASE_URL)
            .remove(KEY_TOKEN)
            .apply()
        cachedBaseUrl = DEFAULT_BASE_URL
        cachedToken = ""
    }

    /** 去掉首尾空格，补齐协议与末尾斜杠；空值保持为空 */
    fun normalizedBaseUrl(raw: String): String {
        var url = raw.trim()
        if (url.isEmpty()) return ""
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            url = "https://$url"
        }
        if (!url.endsWith("/")) url += "/"
        return url
    }

    fun catalogUrl(context: Context): String = getBaseUrl(context) + "catalog.json"

    fun episodeUrl(context: Context, fileName: String): String =
        getBaseUrl(context) + fileName.trimStart('/')

    fun isConfigured(context: Context): Boolean = getBaseUrl(context).isNotBlank()

    /** 只有请求 GitHub raw 且配置了令牌时才添加 Authorization 头 */
    fun authHeadersFor(context: Context, url: String): Map<String, String> {
        val token = getToken(context)
        if (token.isEmpty()) return emptyMap()
        return try {
            val host = URI(url).host ?: ""
            if (host.equals("raw.githubusercontent.com", ignoreCase = true)) {
                mapOf("Authorization" to "Bearer $token")
            } else {
                emptyMap()
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun summary(context: Context): String {
        val url = getBaseUrl(context)
        if (url.isBlank()) return "未配置 MP3 地址（点击设置）"
        val auth = if (getToken(context).isNotBlank()) " · 已配置令牌" else " · 未配置令牌"
        return url + auth
    }
}
