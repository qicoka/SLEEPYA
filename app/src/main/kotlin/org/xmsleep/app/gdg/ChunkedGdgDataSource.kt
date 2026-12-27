package org.xmsleep.app.gdg

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmsleep.app.utils.Logger
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 多线程分块下载 + 边下边播的 Media3 DataSource。
 *
 * GitHub raw 支持 Range 请求，单连接速度慢时把整集按 CHUNK_SIZE 切块，
 * 用最多 THREADS 个连接并发下载，直接写入 Music/SLEEPYA 下的稀疏 .part 文件；
 * ExoPlayer 按顺序读取，所需块未就绪时等待并优先调度该块，
 * 全部块完成后把 .part 重命名为 NNN.mp3，之后播放直接命中本地完整文件。
 * 中途停止会保留已完成块索引，下次继续下载剩余块。
 */
@UnstableApi
class ChunkedGdgDataSource private constructor(
    private val headers: Map<String, String>,
    private val client: OkHttpClient
) : DataSource {

    companion object {
        private const val TAG = "ChunkedGdgDataSource"
        private const val CHUNK_SIZE = 256L * 1024L // 256 KiB/块
        private const val THREADS = 6
        private const val MAX_RETRY = 2
        private const val MIN_VALID_BYTES = 100_000L
        private const val MAX_PART_BYTES = 1_000_000_000L

        /** 跨 DataSource 实例去重，避免 ExoPlayer 重开时重复请求同一个块 */
        private val inFlight = ConcurrentHashMap<String, MutableSet<Int>>()

        /** 当前正在播放的分块下载器；切集时取消上一集尚未开始的排队块，避免多路抢带宽 */
        @Volatile
        private var active: ChunkedGdgDataSource? = null

        fun factory(headers: Map<String, String>): DataSource.Factory = Factory(headers)
    }

    class Factory(private val headers: Map<String, String>) : DataSource.Factory {
        private val client = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        override fun createDataSource(): DataSource = ChunkedGdgDataSource(headers, client)
    }

    /** close() 后已提交的块继续下完以保留断点，因此下次 open() 需重建线程池 */
    private fun newExecutor(): ExecutorService = Executors.newFixedThreadPool(THREADS) { r ->
        Thread(r, "gdg-chunk").apply { isDaemon = true }
    }

    private var executor: ExecutorService = newExecutor()
    private val rafLock = Any()
    private var raf: RandomAccessFile? = null
    private var fallback: DataSource? = null
    private var dataSpec: DataSpec? = null
    private var position = 0L
    private var endPosition = 0L
    private var fileLength = 0L
    private var chunkCount = 0
    private val doneChunks = ConcurrentHashMap.newKeySet<Int>()
    private val futures = ConcurrentHashMap<Int, Future<*>>()
    private var flightSet: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val finalized = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private fun partsDir(): File = GdgStorage.partsDir().apply { mkdirs() }

    private fun requestBuilder(url: String, range: String? = null): Request.Builder =
        Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (range != null) header("Range", range)
        }

    /** 清理超量的未完成分块文件 */
    private fun cleanupParts() {
        val dir = partsDir()
        val files = dir.listFiles() ?: return
        if (files.sumOf { it.length() } <= MAX_PART_BYTES) return
        files.filter { it.name.endsWith(".part") || it.name.endsWith(".done") }
            .sortedBy { it.lastModified() }
            .forEach { runCatching { it.delete() } }
    }

    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun open(spec: DataSpec): Long {
        closed.set(false)
        if (executor.isShutdown) executor = newExecutor()
        synchronized(rafLock) {
            runCatching { raf?.close() }
            raf = null
        }
        fallback = null
        dataSpec = spec
        position = spec.position
        val url = spec.uri.toString()
        val name = File(spec.uri.lastPathSegment.orEmpty()).name
        if (!name.matches(Regex("""^\d+\.mp3$"""))) {
            return fallbackToHttp(spec, "非目录 MP3 文件名")
        }

        val finalFile = File(GdgStorage.downloadsDir(), name)
        if (finalFile.isFile && finalFile.length() > MIN_VALID_BYTES) {
            val local = FileDataSource()
            fallback = local
            val localSpec = DataSpec.Builder()
                .setUri(Uri.fromFile(finalFile))
                .setPosition(spec.position)
                .setLength(spec.length)
                .build()
            Logger.d(TAG, "DataSource 读取本地完整 MP3: $name")
            return local.open(localSpec)
        }

        cleanupParts()

        // 用 HEAD 获取文件大小并确认支持 Range；不支持则退化为普通单流播放
        val totalLength = try {
            client.newCall(requestBuilder(url).head().build()).execute().use { resp ->
                if (!resp.isSuccessful) return fallbackToHttp(spec, "HEAD HTTP ${resp.code}")
                val len = resp.header("Content-Length")?.toLongOrNull()
                    ?: return fallbackToHttp(spec, "HEAD 缺少 Content-Length")
                if (resp.header("Accept-Ranges").equals("none", ignoreCase = true)) {
                    return fallbackToHttp(spec, "服务器不支持 Range")
                }
                len
            }
        } catch (e: IOException) {
            return fallbackToHttp(spec, "HEAD 失败: ${e.message}")
        }
        if (totalLength <= MIN_VALID_BYTES) return fallbackToHttp(spec, "文件过小: $totalLength")

        val part = File(partsDir(), "$name.part")
        val doneFile = File(partsDir(), "$name.done")
        fileLength = totalLength
        chunkCount = ((totalLength + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
        synchronized(rafLock) {
            raf?.close()
            raf = if (!part.isFile || part.length() != totalLength) {
                runCatching { doneFile.delete() }
                RandomAccessFile(part, "rw").apply { setLength(totalLength) }
            } else {
                RandomAccessFile(part, "rw")
            }
        }
        val previous = active
        active = this
        if (previous != null && previous !== this) previous.cancelQueued()

        doneChunks.clear()
        futures.clear()
        flightSet = inFlight.getOrPut(name) { ConcurrentHashMap.newKeySet() }
        finalized.set(false)
        if (doneFile.isFile) {
            runCatching {
                doneFile.readLines().forEach { line ->
                    line.trim().toIntOrNull()?.takeIf { it in 0 until chunkCount }?.let { doneChunks.add(it) }
                }
            }
        }

        endPosition = if (spec.length == C.LENGTH_UNSET.toLong()) totalLength
        else minOf(totalLength, spec.position + spec.length)

        // 优先调度播放起点附近的块，保证尽快出声；其余块并发下载
        val order = (0 until chunkCount).sortedBy { idx ->
            val chunkStart = idx * CHUNK_SIZE
            when {
                spec.position in chunkStart until chunkStart + CHUNK_SIZE -> -1L
                chunkStart >= spec.position -> chunkStart - spec.position
                else -> Long.MAX_VALUE - (spec.position - chunkStart)
            }
        }
        for (idx in order) {
            scheduleChunk(idx, url, part, doneFile)
        }

        Logger.d(TAG, "分块下载 $name: ${totalLength} 字节 / ${chunkCount} 块 / ${THREADS} 线程，已完成 ${doneChunks.size} 块")
        return endPosition - position
    }

    /** 取消尚未开始的排队块；正在下载的块自然收尾并写入 .done，切回时可续传 */
    private fun cancelQueued() {
        futures.values.forEach { runCatching { it.cancel(false) } }
        futures.clear()
        flightSet.clear()
    }

    private fun fallbackToHttp(spec: DataSpec, reason: String): Long {
        Logger.w(TAG, "退化为单流下载: $reason")
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(60_000)
            .setAllowCrossProtocolRedirects(true)
            .apply { if (headers.isNotEmpty()) setDefaultRequestProperties(headers) }
            .createDataSource()
        fallback = http
        return http.open(spec)
    }

    private fun scheduleChunk(idx: Int, url: String, part: File, doneFile: File) {
        if (doneChunks.contains(idx) || futures.containsKey(idx) || !flightSet.add(idx)) return
        val start = idx * CHUNK_SIZE
        val end = minOf(fileLength - 1L, start + CHUNK_SIZE - 1L)
        val pool = executor
        val task = pool.submit {
            var attempt = 0
            while (attempt <= MAX_RETRY && !doneChunks.contains(idx)) {
                try {
                    client.newCall(requestBuilder(url, "bytes=$start-$end").get().build())
                        .execute().use { resp ->
                            if (resp.code != 206) throw IOException("Range 不可用: HTTP ${resp.code}")
                            val body = resp.body ?: throw IOException("空响应体")
                            body.byteStream().use { input ->
                                val buf = ByteArray(16 * 1024)
                                var written = 0L
                                val expected = end - start + 1
                                while (written < expected) {
                                    val n = input.read(buf, 0, minOf(buf.size.toLong(), expected - written).toInt())
                                    if (n < 0) break
                                    synchronized(rafLock) {
                                        raf?.let { current ->
                                            current.seek(start + written)
                                            current.write(buf, 0, n)
                                        }
                                    }
                                    written += n
                                }
                                if (written != expected) throw IOException("块 $idx 不完整: $written/$expected")
                            }
                        }
                    doneChunks.add(idx)
                    synchronized(doneFile) {
                        runCatching { doneFile.appendText("$idx\n") }
                    }
                    futures.remove(idx)
                    flightSet.remove(idx)
                    if (doneChunks.size == chunkCount) finalizeIfComplete(part, doneFile)
                    return@submit
                } catch (e: Exception) {
                    attempt++
                    if (attempt > MAX_RETRY || closed.get() || pool.isShutdown) {
                        futures.remove(idx)
                        flightSet.remove(idx)
                        Logger.e(TAG, "块 $idx 下载失败: ${e.message}")
                        return@submit
                    }
                }
            }
            futures.remove(idx)
            flightSet.remove(idx)
        }
        futures[idx] = task
    }

    private fun finalizeIfComplete(part: File, doneFile: File) {
        if (!finalized.compareAndSet(false, true)) return
        synchronized(rafLock) {
            runCatching {
                runCatching { raf?.close() }
                val finalFile = File(GdgStorage.downloadsDir(), part.name.removeSuffix(".part"))
                val renamed = part.renameTo(finalFile)
                raf = if (renamed && !closed.get()) RandomAccessFile(finalFile, "r") else null
                synchronized(doneFile) { runCatching { doneFile.delete() } }
                Logger.d(TAG, "分块下载完成，已生成完整 MP3: ${if (renamed) finalFile else part}")
            }.onFailure { Logger.e(TAG, "合并分块失败: ${it.message}") }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        fallback?.let { return it.read(buffer, offset, length) }
        if (position >= endPosition) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), endPosition - position).toInt()
        val idx = (position / CHUNK_SIZE).toInt()
        val deadline = System.currentTimeMillis() + 90_000L
        while (!doneChunks.contains(idx) && !closed.get()) {
            if (System.currentTimeMillis() > deadline) throw IOException("分块 $idx 下载超时")
            dataSpec?.let { spec ->
                val name = File(spec.uri.lastPathSegment.orEmpty()).name
                val part = File(partsDir(), "$name.part")
                val doneFile = File(partsDir(), "$name.done")
                scheduleChunk(idx, spec.uri.toString(), part, doneFile)
            }
            Thread.sleep(60L)
        }
        if (closed.get()) return C.RESULT_END_OF_INPUT
        return synchronized(rafLock) {
            val current = raf ?: throw IOException("缓存文件未打开")
            current.seek(position)
            val n = current.read(buffer, offset, toRead)
            if (n > 0) position += n
            n
        }
    }

    override fun getUri(): Uri? = dataSpec?.uri

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { fallback?.close() }
        fallback = null
        // 已提交的块继续下完并写入 .done，保证后台继续把整集保存到本地
        executor.shutdown()
        synchronized(rafLock) {
            runCatching { raf?.close() }
            raf = null
        }
    }
}
