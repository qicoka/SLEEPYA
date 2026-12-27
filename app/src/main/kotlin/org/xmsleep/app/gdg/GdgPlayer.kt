package org.xmsleep.app.gdg

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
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
 * 边加载边播放：ExoPlayer 通过 ChunkedGdgDataSource 多线程 Range 分块下载云端 MP3，
 * 直接写入手机公共目录 Music/SLEEPYA 下的 .parts 临时文件，整集完成后成为 NNN.mp3；
 * 下次播放直接读本地完整 MP3。私有仓库请求携带 Authorization: Bearer <PAT>。
 */
class GdgPlayer private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "GdgPlayer"
        private const val MIN_VALID_BYTES = 100_000L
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

    private var player: ExoPlayer? = null
    private var ticker: Job? = null
    private var configSignature = ""
    /** 当前正在播放的集数文件名，用于切集/退出时准确保存或清除断点 */
    private var activeMediaId: String? = null
    /** 「下一曲」4 拍循环：0=本地完整集，1~3=云端新集 */
    private var nextCycleStep = 0
    /** 最近选过的云端集，避免 3 拍内重复 */
    private val recentCloud = ArrayDeque<Int>()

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

    /** 完整 MP3 与分块下载目录 /sdcard/Music/SLEEPYA */
    private fun downloadsDir(): File = GdgStorage.downloadsDir()

    private fun exportedFile(fileName: String): File = File(downloadsDir(), File(fileName).name)

    /** Music/SLEEPYA 下是否已有该集的完整 MP3 */
    private fun hasCompleteLocal(fileName: String): Boolean {
        val local = exportedFile(fileName)
        return local.isFile && local.length() > MIN_VALID_BYTES
    }

    private fun progressPrefs(): SharedPreferences =
        appContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)

    /** 播放进度按数据源隔离，切换地址后不会串用旧进度（保留原有作用域哈希） */
    private fun progressScope(): String =
        (GdgSourceConfig.getBaseUrl(appContext) + "|3.1").hashCode().toUInt().toString(16)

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
            var count = 0
            var bytes = 0L
            runCatching {
                downloadsDir().listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".mp3", ignoreCase = true) && f.length() > MIN_VALID_BYTES) {
                        count++
                        bytes += f.length()
                    }
                }
            }
            _cachedCount.value = count
            _cachedBytes.value = bytes
        }
    }

    fun clearCache() {
        cacheScope.launch {
            runCatching {
                downloadsDir().listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith(".mp3", ignoreCase = true) || f.name.endsWith(".part"))) {
                        f.delete()
                    }
                }
                GdgStorage.partsDir().deleteRecursively()
            }
            _cachedCount.value = 0
            _cachedBytes.value = 0L
        }
    }

    /** 本地完整 MP3 优先；没有则走云端 URL 由分块下载器边下边播 */
    private fun mediaItemFor(ep: GdgEpisode): MediaItem {
        val name = File(ep.file).name
        val local = exportedFile(name)
        if (local.isFile && local.length() > MIN_VALID_BYTES) {
            Logger.d(TAG, "命中本地完整 MP3: ${local.absolutePath}")
            return MediaItem.Builder()
                .setUri(Uri.fromFile(local))
                .setMediaId(name)
                .build()
        }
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
        // 6 线程 Range 分块下载，边下边播，整集完成后直接成为 Music/SLEEPYA/NNN.mp3
        val chunkedFactory = ChunkedGdgDataSource.factory(headers)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, chunkedFactory)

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

    /**
     * 随机选集：本地有完整 MP3 时只在本地完整集里随机；
     * 本地没有完整集时从云端全集里随机（不把只有缓存片段的集当成本地完整集）。
     */
    private fun randomIndex(preferLocal: Boolean, excludeIndex: Int = -1): Int {
        val list = _episodes.value
        if (list.isEmpty()) return -1
        val candidates = list.indices.filter { it != excludeIndex }
        if (candidates.isEmpty()) return 0
        if (preferLocal) {
            val local = candidates.filter { hasCompleteLocal(list[it].file) }
            if (local.isNotEmpty()) {
                val chosen = local.random()
                Logger.d(TAG, "命中本地完整 MP3: ${list[chosen].file}")
                return chosen
            }
            Logger.d(TAG, "本地无完整 MP3，从云端随机")
        }
        return candidates.random()
    }

    /** 从首页按钮播放：有未播完的断点先续播，否则优先本地完整集随机开始 */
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

    /**
     * 首页「下一曲」按 1 本地 + 3 云端循环：
     * 第 1 拍在本地完整 MP3 中随机（无本地完整集则退化云端）；
     * 第 2~4 拍优先从尚未下载完整的云端集随机，边下边播并保存到本地。
     */
    @UnstableApi
    fun nextRandom(context: Context = appContext) {
        if (_episodes.value.isEmpty()) {
            playRandom(context)
            return
        }
        val list = _episodes.value
        val exclude = _currentIndex.value
        val candidates = list.indices.filter { it != exclude }
        if (candidates.isEmpty()) return
        val step = nextCycleStep % 4
        nextCycleStep = (step + 1) % 4
        val local = candidates.filter { hasCompleteLocal(list[it].file) }
        val target = if (step == 0) {
            if (local.isNotEmpty()) {
                val chosen = local.random()
                Logger.d(TAG, "下一曲 1/4 本地完整 MP3: ${list[chosen].file}")
                chosen
            } else {
                Logger.d(TAG, "下一曲 1/4 无本地完整 MP3，改从云端随机")
                candidates.random()
            }
        } else {
            val cloud = candidates.filter { !hasCompleteLocal(list[it].file) }
            val pool = cloud.ifEmpty { candidates }
            val fresh = pool.filter { it !in recentCloud }
            val chosen = fresh.ifEmpty { pool }.random()
            recentCloud.addLast(chosen)
            if (recentCloud.size > 3) recentCloud.removeFirst()
            Logger.d(TAG, "下一曲 ${step + 1}/4 云端新集: ${list[chosen].file}")
            chosen
        }
        play(context, list, target)
    }

    /** 开始从指定集播放；会暂停白噪音，避免与相声叠加 */
    @UnstableApi
    fun play(context: Context, list: List<GdgEpisode>, startIndex: Int) {
        if (list.isEmpty() || startIndex !in list.indices) return
        if (!GdgStorage.ensureWritable(context)) {
            _errorMessage.value = "请开启「所有文件访问权限」，以缓存到 Music/SLEEPYA"
            _isPlaying.value = false
            _active.value = false
            _isLoading.value = false
            GdgStorage.managePermissionIntent(context)?.let { intent ->
                runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            return
        }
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

    /** 清理旧版流式分片缓存与 App 私有缓存，保留 .parts 下的分块下载进度 */
    private fun cleanupStaleCaches() {
        cacheScope.launch {
            runCatching { File(GdgStorage.downloadsDir(), "cache").deleteRecursively() }
            GdgStorage.downloadsDir().listFiles()
                ?.filter { it.isFile && it.name.endsWith(".part") }
                ?.forEach { runCatching { it.delete() } }
            runCatching { File(appContext.filesDir, "gdg_cache").deleteRecursively() }
        }
    }

    /** 设置页修改地址/令牌后调用，下次播放自动使用新鉴权 */
    fun onConfigChanged() {
        configSignature = ""
        cleanupStaleCaches()
        refreshCacheStats()
    }

    fun dispose() {
        stop()
        cacheScope.cancel()
        player?.release()
        player = null
        scope.cancel()
    }
}
