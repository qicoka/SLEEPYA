package org.xmsleep.app.audio

import androidx.media3.exoplayer.DefaultLoadControl

/**
 * 低起播延迟缓冲策略：默认 ExoPlayer 需缓冲 2.5 秒才开播，
 * 这里收到约 0.25 秒音频即开始播放，点击按钮后更快出声。
 */
object PlaybackBuffers {
    fun lowLatency(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            15_000, // minBufferMs
            50_000, // maxBufferMs
            250,    // bufferForPlaybackMs
            500     // bufferForPlaybackAfterRebufferMs
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
}
