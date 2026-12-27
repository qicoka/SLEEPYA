package org.xmsleep.app.gdg

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmsleep.app.audio.AudioManager
import org.xmsleep.app.utils.Logger
import java.io.File

/**
 * 郭德纲相声单曲连续播放器（与白噪音互斥，避免混音）。
 * 边加载边播放：ExoPlayer 通过 Media3 CacheDataSource 流式读取云端 MP3，
 * 收到的音频数据实时写入应用私有缓存，下次播放优先命中本地缓存片段；
 * 私有仓库请求由 DefaultHttpDataSource 携带 Authorization: Bearer <PAT>。
 */
class GdgPlayer private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "GdgPlayer"
        private const val CACHE_ROOT = "gdg_cache"
        private const val CACHE_VERSION = "3.0" // 音频精修版本变化后自动弃用旧缓存
        private const val MIN_VALID_BYTES = 100_000L
        private const val MAX_CACHE_BYTES = 1_000_000_000L // 本地缓存上限 1 GB，LRU 淘汰
        private const val PROGRESS_PREFS = "gdg_playback_progress"
        private const val SAVE_INTERVAL_TICKS = 10 // 每 5 秒落盘一次播放位置

        @Volatile
        private var instance: GdgPlayer? = null

        fun getInstance(context: Context): GdgPlayer = instance ?: synchronized(this) {
            instance ?: GdgPlayer(context.applicationContext).also { instance = it }
        }

        /** 在后台线程完成单例初始化与旧缓存清理，避免主线程 Keystore/磁盘 IO 阻塞 */
        fun preload(context: Context) {
            getInstance(context)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // 播放流直接写入 Media3 SimpleCache，不再单独后台重复下载整集
    private var mediaCache: SimpleCache? = null

    private var player: ExoPlayer? = null
    private var ticker: Job? = null
    private var configSignature = ""
    /** 当前正在播放的集数文件名，用于切集/退出时准确保存或清除断点 */
    private var activeMediaId: String? = null

    private val _episodes = MutableStateFlow<List<GdgEpisode>>(emptyList())
    val episodes: StateFlow<List<GdgEpisode>> = _episodes.asStateFlow()

    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    /** 点击即生效的播放态：UI 动效不等网络缓冲，再点即停 */
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /** 已发起播放但尚未真正出声（网络缓冲/起播中），用于按钮上的加载圈圈 */
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /** 用户/媒体面板主动暂停（区别于停止），暂停时保留倒计时 */
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _cachedCount = MutableStateFlow(0)
    val cachedCount: StateFlow<Int> = _cachedCount.asStateFlow()

    private val _cachedBytes = MutableStateFlow(0L)
    val cachedBytes: StateFlow<Long> = _cachedBytes.asStateFlow()

    private val configKey: String
        get() = GdgSourceConfig.getBaseUrl(appContext) + "|" + GdgSourceConfig.getToken(appContext)

    init {
        cleanupStaleCaches()
        refreshCacheStats()
    }

    /** 缓存目录按 baseUrl 区分，避免切换数据源后混用旧文件 */
    private fun cacheDir(): File {
        val key = (GdgSourceConfig.getBaseUrl(appContext) + "|" + CACHE_VERSION).hashCode().toUInt().toString(16)
        return File(File(appContext.filesDir, CACHE_ROOT), key).apply { mkdirs() }
    }

    /** Media3 本地缓存实例：与播放流共用，边播边写入，不额外重复下载 */
    @Synchronized
    private fun cache(): SimpleCache {
        val current = mediaCache
        if (current != null) return current
        val created = SimpleCache(
            cacheDir(),
            LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
            StandaloneDatabaseProvider(appContext)
        )
        mediaCache = created
        return created
    }

    /** 与 CacheDataSource 的 cacheKeyFactory（默认 URL）保持一致 */
    private fun cacheKey(fileName: String): String =
        GdgSourceConfig.episodeUrl(appContext, File(fileName).name)

    /** 该集是否已有本地缓存片段（>0 即可以先从本地读起） */
    private fun hasCachedData(fileName: String): Boolean =
        runCatching {
            cache().getCachedSpans(cacheKey(fileName)).any { it.isCached && it.length > MIN_VALID_BYTES }
        }.getOrDefault(false)

    private fun progressPrefs(): SharedPreferences =
        appContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)

    /** 播放进度按数据源隔离，切换地址后不会串用旧进度 */
    private fun progressScope(): String = cacheDir().name

    private fun savedPosition(fileName: String): Long {
        val name = File(fileName).name
        val scope = progressScope()
        val pos = progressPrefs().getLong("${scope}:pos:${name}", 0L)
        val dur = progressPrefs().getLong("${scope}:dur:${name}", 0L)
        // 已接近结尾的进度不再续播
        return if (pos > 0L && (dur <= 0L || pos < dur - 5_000L)) pos else 0L
    }

    private fun saveProgress(fileName: String?, positionMs: Long, durationMs: Long) {
        if (fileName.isNullOrBlank() || positionMs <= 0L) return
        val name = File(fileName).name
        val scope = progressScope()
        progressPrefs().edit()
            .putLong("${scope}:pos:${name}", positionMs)
            .putLong("${scope}:dur:${name}", durationMs)
            .putString("${scope}:last_file", name)
            .apply()
    }

    private fun clearProgress(fileName: String?) {
        if (fileName.isNullOrBlank()) return
        val name = File(fileName).name
        val scope = progressScope()
        progressPrefs().edit()
            .remove("${scope}:pos:${name}")
            .remove("${scope}:dur:${name}")
            .apply()
    }

    /** 最近一次播放的集数（按当前数据源） */
    private fun lastPlayedEpisode(): GdgEpisode? {
        val name = progressPrefs().getString("${progressScope()}:last_file", null) ?: return null
        return _episodes.value.firstOrNull { File(it.file).name == name }
    }

    fun refreshCacheStats() {
        cacheScope.launch {
            val c = runCatching { cache() }.getOrNull() ?: return@launch
            var count = 0
            var bytes = 0L
            runCatching {
                for (key in c.keys) {
                    var len = 0L
                    for (span in c.getCachedSpans(key)) if (span.isCached) len += span.length
                    if (len > MIN_VALID_BYTES) {
                        count++
                        bytes += len
                    }
                }
            }
            _cachedCount.value = count
            _cachedBytes.value = bytes
        }
    }

    fun clearCache() {
        cacheScope.launch {
            val c = runCatching { cache() }.getOrNull() ?: return@launch
            runCatching { c.keys.toList().forEach { c.removeResource(it) } }
            _cachedCount.value = 0
            _cachedBytes.value = 0L
        }
    }

    /**
     * 本地缓存优先 + 边加载边播放：
     * CacheDataSource 会优先从本地缓存读取已下载的字节，未缓存部分直接流式拉取并实时落盘，
     * 收到首段音频即可起播，不需要等整集下载完成。
     */
    private fun mediaItemFor(ep: GdgEpisode): MediaItem {
        val name = File(ep.file).name
        if (hasCachedData(name)) Logger.d(TAG, "命中本地缓存: $name")
        return MediaItem.Builder()
            .setUri(GdgSourceConfig.episodeUrl(appContext, ep.file))
            .setMediaId(name)
            .build()
    }

    /** 停止或切集前记录当前集数的播放位置 */
    private fun saveCurrentProgress() {
        val p = player ?: return
        val name = p.currentMediaItem?.mediaId ?: activeMediaId ?: return
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        val pos = p.currentPosition.coerceAtLeast(0L)
        if (dur <= 0L || pos <= 0L || pos >= dur - 5_000L) return
        saveProgress(name, pos, dur)
        Logger.d(TAG, "保存播放进度: $name @ ${pos}ms / ${dur}ms")
    }

    @UnstableApi
    private fun ensurePlayer(): ExoPlayer {
        val signature = configKey
        val existing = player
        if (existing != null && signature == configSignature) return existing
        existing?.release()
        stopTicker()

        val headers = GdgSourceConfig.authHeadersFor(appContext, GdgSourceConfig.getBaseUrl(appContext))
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(60_000)
            .setAllowCrossProtocolRedirects(true)
            .apply {
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
            }
        // CacheDataSource：本地缓存优先读磁盘，未缓存部分边播边写入缓存；鉴权头继续生效
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache())
            .setUpstreamDataSourceFactory(httpDataSourceFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, cacheDataSourceFactory)

        val created = ExoPlayer.Builder(appContext)
            .setLoadControl(org.xmsleep.app.audio.PlaybackBuffers.lowLatency())
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true
                )
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                        _isPlaying.value = isPlayingNow
                        _currentIndex.value = this@apply.currentMediaItemIndex
                        if (isPlayingNow) {
                            _isLoading.value = false
                            _paused.value = false
                            startTicker()
                        } else {
                            // 区分主动暂停与缓冲/结束；暂停时保留倒计时
                            _paused.value = !this@apply.playWhenReady && this@apply.mediaItemCount > 0
                            saveCurrentProgress()
                            stopTicker()
                            refreshCacheStats()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            activeMediaId?.let { clearProgress(it) }
                            _isLoading.value = false
                        } else if (playbackState == Player.STATE_BUFFERING && _active.value) {
                            _isLoading.value = true
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        // 自动切到下一集时，上一集已播完，清除其断点
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            activeMediaId?.let { clearProgress(it) }
                        }
                        activeMediaId = mediaItem?.mediaId
                        _currentIndex.value = this@apply.currentMediaItemIndex
                        _positionMs.value = 0L
                        _errorMessage.value = null
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        val msg = error.message ?: error.errorCodeName
                        Logger.e(TAG, "相声播放失败: $msg", error)
                        _errorMessage.value = "播放失败：$msg（请检查 MP3 地址与访问令牌）"
                        _isPlaying.value = false
                        _active.value = false
                        _isLoading.value = false
                        stopTicker()
                    }
                })
            }
        player = created
        configSignature = signature
        refreshCacheStats()
        return created
    }

    private fun startTicker() {
        stopTicker()
        ticker = scope.launch {
            var ticks = 0
            while (isActive) {
                player?.let { p ->
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                    _positionMs.value = pos
                    _durationMs.value = dur
                    if (++ticks >= SAVE_INTERVAL_TICKS) {
                        ticks = 0
                        val name = p.currentMediaItem?.mediaId ?: activeMediaId
                        if (name != null && dur > 0L) saveProgress(name, pos, dur)
                        refreshCacheStats()
                    }
                }
                delay(500L)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    /** 仅载入目录，不自动播放 */
    fun setEpisodes(list: List<GdgEpisode>, replace: Boolean = false) {
        if (list.isEmpty()) return
        if (replace || _episodes.value.isEmpty()) _episodes.value = list
    }

    @UnstableApi
    private fun playAt(list: List<GdgEpisode>, startIndex: Int, playWhenReady: Boolean = true) {
        if (list.isEmpty() || startIndex !in list.indices) return
        // 切集前先保存正在播放的这一集
        saveCurrentProgress()
        val p = ensurePlayer()
        val items = list.map { mediaItemFor(it) }
        val resumeMs = savedPosition(list[startIndex].file)
        activeMediaId = File(list[startIndex].file).name
        p.setMediaItems(items, startIndex, resumeMs)
        p.prepare()
        p.playWhenReady = playWhenReady
        _active.value = playWhenReady
        _isLoading.value = playWhenReady
        _paused.value = false
        _currentIndex.value = startIndex
        _positionMs.value = resumeMs
        if (resumeMs > 0L) Logger.d(TAG, "从上一次位置续播: ${list[startIndex].file} @ ${resumeMs}ms")
    }

    /** 优先从已缓存到本地的集数随机选，本地没有时才选云端集数 */
    private fun randomIndex(preferLocal: Boolean, excludeIndex: Int = -1): Int {
        val list = _episodes.value
        if (list.isEmpty()) return -1
        val candidates = list.indices.filter { it != excludeIndex }
        if (candidates.isEmpty()) return 0
        if (preferLocal) {
            val local = candidates.filter { hasCachedData(list[it].file) }
            if (local.isNotEmpty()) return local.random()
        }
        return candidates.random()
    }

    /** 从首页按钮播放：有未播完的断点先续播，否则优先本地已缓存集数随机开始 */
    @UnstableApi
    fun playRandom(context: Context) {
        if (_episodes.value.isEmpty()) {
            val bundled = GdgCatalog.loadBundled(context)
            if (bundled.isEmpty()) return
            _episodes.value = bundled
        }
        val list = _episodes.value
        val last = lastPlayedEpisode()
        val resumeIndex = if (last != null && savedPosition(last.file) > 0L) list.indexOf(last) else -1
        val target = if (resumeIndex >= 0) resumeIndex else randomIndex(preferLocal = true)
        if (target >= 0) play(context, list, target)
    }

    /** 首页「下一曲」：随机切到另一集并立即播放，优先本地已缓存集数 */
    @UnstableApi
    fun nextRandom(context: Context = appContext) {
        if (_episodes.value.isEmpty()) {
            playRandom(context)
            return
        }
        val list = _episodes.value
        val target = randomIndex(preferLocal = true, excludeIndex = _currentIndex.value)
        if (target >= 0) play(context, list, target)
    }

    /** 开始从指定集播放；会暂停白噪音，避免与相声叠加 */
    @UnstableApi
    fun play(context: Context, list: List<GdgEpisode>, startIndex: Int) {
        if (list.isEmpty() || startIndex !in list.indices) return
        _episodes.value = list
        _errorMessage.value = null
        _active.value = true
        try {
            AudioManager.getInstance().pauseAllSounds()
        } catch (e: Exception) {
            Logger.w(TAG, "暂停白噪音失败: ${e.message}")
        }
        playAt(list, startIndex)
    }

    @UnstableApi
    fun togglePlayPause() {
        val p = ensurePlayer()
        if (p.mediaItemCount == 0) return
        p.playWhenReady = !p.playWhenReady
        _active.value = p.playWhenReady
        _paused.value = !p.playWhenReady
        _isLoading.value = p.playWhenReady && !_isPlaying.value
    }

    @UnstableApi
    fun next() {
        val p = ensurePlayer()
        if (p.hasNextMediaItem()) {
            val target = p.currentMediaItemIndex + 1
            val list = _episodes.value
            if (target in list.indices) playAt(list, target, p.playWhenReady)
            else {
                p.seekToNextMediaItem()
                p.playWhenReady = true
            }
        }
    }

    @UnstableApi
    fun prev() {
        val p = ensurePlayer()
        if (p.currentPosition > 5_000L) {
            p.seekTo(0L)
        } else if (p.hasPreviousMediaItem()) {
            val target = p.currentMediaItemIndex - 1
            val list = _episodes.value
            if (target in list.indices) playAt(list, target, p.playWhenReady)
            else {
                p.seekToPreviousMediaItem()
                p.playWhenReady = true
            }
        }
    }

    @UnstableApi
    fun seekTo(positionMs: Long) {
        ensurePlayer().seekTo(positionMs.coerceAtLeast(0L))
    }

    @UnstableApi
    fun stop() {
        // 必须在 stop() 前读取 currentPosition，停止后会归零
        saveCurrentProgress()
        player?.stop()
        player?.clearMediaItems()
        activeMediaId = null
        _isPlaying.value = false
        _active.value = false
        _isLoading.value = false
        _paused.value = false
        _currentIndex.value = -1
        _positionMs.value = 0L
        _durationMs.value = 0L
        stopTicker()
    }

    @Synchronized
    private fun releaseCache() {
        runCatching { mediaCache?.release() }
        mediaCache = null
    }

    /** 切换数据源后清理旧地址对应的缓存目录，避免无用文件长期占用空间 */
    private fun cleanupStaleCaches() {
        cacheScope.launch {
            releaseCache()
            val current = cacheDir()
            val root = File(appContext.filesDir, CACHE_ROOT)
            root.listFiles()
                ?.filter { it.isDirectory && it.absolutePath != current.absolutePath }
                ?.forEach { dir -> runCatching { dir.deleteRecursively() } }
            // 清理历史遗留的 .part 片段
            current.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".part") }
                ?.forEach { runCatching { it.delete() } }
        }
    }

    /** 设置页修改地址/令牌后调用，下次播放自动使用新鉴权 */
    fun onConfigChanged() {
        configSignature = ""
        releaseCache()
        cleanupStaleCaches()
        refreshCacheStats()
    }

    fun dispose() {
        stop()
        releaseCache()
        cacheScope.cancel()
        player?.release()
        player = null
        scope.cancel()
    }
}
