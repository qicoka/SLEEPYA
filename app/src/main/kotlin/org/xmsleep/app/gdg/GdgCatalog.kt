package org.xmsleep.app.gdg

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmsleep.app.utils.Logger
import java.io.IOException
import java.util.concurrent.TimeUnit

data class GdgEpisode(
    val index: Int,
    val title: String,
    val artist: String? = null,
    val file: String,
    @SerializedName("sourceUrl") val sourceUrl: String? = null,
    val page: Int? = null
)

data class GdgCatalogFile(
    val version: String? = null,
    val source: String? = null,
    val count: Int = 0,
    val episodes: List<GdgEpisode> = emptyList()
)

/**
 * 郭德纲相声目录：优先使用 App 内置的相声清单，
 * 若配置的 MP3 地址下存在 catalog.json 则在线刷新。
 */
object GdgCatalog {
    private const val TAG = "GdgCatalog"
    private const val ASSET_NAME = "gdg_catalog.json"
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cached: List<GdgEpisode>? = null

    fun loadBundled(context: Context): List<GdgEpisode> {
        cached?.let { return it }
        return try {
            val json = context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
            val parsed = gson.fromJson(json, GdgCatalogFile::class.java)
            val list = parsed?.episodes.orEmpty()
            if (list.isNotEmpty()) cached = list
            list
        } catch (e: Exception) {
            Logger.e(TAG, "读取内置相声目录失败: ${e.message}", e)
            emptyList()
        }
    }

    private fun requestBuilder(url: String, context: Context, noCache: Boolean = false): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SLEEPYA")
        if (noCache) {
            builder.header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
        }
        GdgSourceConfig.authHeadersFor(context, url).forEach { (k, v) -> builder.header(k, v) }
        return builder
    }

    /** 从用户配置的 baseUrl 拉取 catalog.json，失败时保留内置清单 */
    suspend fun refreshFromRemote(context: Context): Result<List<GdgEpisode>> = withContext(Dispatchers.IO) {
        if (!GdgSourceConfig.isConfigured(context)) {
            return@withContext Result.failure(IOException("未配置 MP3 地址"))
        }
        val url = GdgSourceConfig.catalogUrl(context)
        try {
            client.newCall(requestBuilder(url, context, noCache = true).build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("HTTP ${resp.code}"))
                }
                val json = resp.body?.string() ?: return@withContext Result.failure(IOException("空响应"))
                val parsed = gson.fromJson(json, GdgCatalogFile::class.java)
                val list = parsed?.episodes.orEmpty()
                if (list.isEmpty()) return@withContext Result.failure(IOException("目录为空"))
                cached = list
                Result.success(list)
            }
        } catch (e: Exception) {
            Logger.w(TAG, "在线目录加载失败: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * 测试当前地址是否可访问：优先验证 catalog.json，
     * 若目录不存在则尝试 HEAD 001.mp3。
     */
    suspend fun testConnection(context: Context): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = GdgSourceConfig.getBaseUrl(context)
        if (baseUrl.isBlank()) {
            return@withContext Result.failure(IOException("请先填写 MP3 文件基础地址"))
        }
        val catalogUrl = baseUrl + "catalog.json"
        try {
            client.newCall(requestBuilder(catalogUrl, context, noCache = true).build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val json = resp.body?.string().orEmpty()
                    val parsed = gson.fromJson(json, GdgCatalogFile::class.java)
                    val count = parsed?.episodes?.size ?: 0
                    if (count > 0) return@withContext Result.success("连接成功，目录共 $count 集")
                }
            }
        } catch (e: Exception) {
            Logger.w(TAG, "catalog.json 检测失败: ${e.message}")
        }

        val firstUrl = baseUrl + "001.mp3"
        try {
            val head = requestBuilder(firstUrl, context).head().build()
            client.newCall(head).execute().use { resp ->
                if (resp.isSuccessful || resp.code == 206) {
                    return@withContext Result.success("连接成功，可访问 001.mp3")
                }
                Result.failure(IOException("HTTP ${resp.code}（私有仓库请确认已填有效的 GitHub 令牌）"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
