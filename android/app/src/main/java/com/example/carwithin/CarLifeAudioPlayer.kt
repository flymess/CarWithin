/*
 * CarWithin - CarLife 音频本地播放
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v15: 仪表没有音频输出设备，CarLife 的 MEDIA / TTS / VR 音频只能在本机播放。
 * 播放器跑在自己的线程上：网络读线程只做入队，绝不阻塞视频链路。
 *
 * 路径判定交给纯逻辑的 CarLifeAudioRouter：
 *  - ADTS 帧头 → 剥掉 ADTS 头 → MediaCodec(audio/mp4a-latm) 解码 → AudioTrack；
 *    解码器吃的是裸 AAC，采样率/声道/AOT 由 ADTS 头拼成 csd-0 传进去；
 *  - 其它 → 当作 PCM s16le 直接写 AudioTrack。
 */
package com.example.carwithin

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.util.ArrayDeque

/** CarLife 音频播放开关与参数的读取（SharedPreferences("projection")）。 */
internal object CarLifeAudioSettings {
    const val PREFS = "projection"
    const val KEY_LOCAL = "carlife_audio_local"
    const val KEY_RATE = "carlife_audio_rate"
    const val KEY_CHANNELS = "carlife_audio_channels"

    /** 读取播放配置；偏好被写坏时回落到默认值。 */
    fun read(context: Context): CarLifeAudioConfig = try {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        CarLifeAudioConfig.normalize(
            prefs.getBoolean(KEY_LOCAL, true),
            prefs.getInt(KEY_RATE, CarLifeAudioConfig.DEFAULT_RATE),
            prefs.getInt(KEY_CHANNELS, CarLifeAudioConfig.DEFAULT_CHANNELS),
        )
    } catch (_: Exception) {
        CarLifeAudioConfig()
    }
}

/**
 * CarLife 音频本地播放器。
 *
 * 生命周期：CarLifeSession 创建时 [start]，close() 时 [stop]。
 * 日志：PXC_AUDIO_PLAY（模式/采样率/声道/累计字节，每 5 秒）、PXC_AUDIO_FOCUS。
 */
internal class CarLifeAudioPlayer(
    private val context: Context,
    private val config: CarLifeAudioConfig,
    private val log: (level: String, event: String, detail: String) -> Unit,
) {
    private val router = CarLifeAudioRouter(config.local)
    private val queue = ArrayDeque<ByteArray>()
    private val lock = Object()

    @Volatile
    private var running = false

    @Volatile
    private var released = false
    private var worker: Thread? = null
    private var track: AudioTrack? = null
    private var decoder: MediaCodec? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusRequested = false
    private var bytesWritten = 0L
    private var lastReport = 0L
    private var sampleRate = config.sampleRate
    private var channels = config.channels
    private var ptsUs = 0L

    /** 最近一帧识别出的模式。 */
    val mode: CarLifeAudioFormat.Mode? get() = router.mode

    /** 已播放（已路由）的帧数。 */
    val frames: Long get() = router.frames

    /** 已写入 AudioTrack 的字节数。 */
    val bytes: Long get() = bytesWritten

    /** 启动播放线程；开关关闭时只记一行日志，什么都不做。 */
    fun start() {
        if (!config.local) {
            log("INFO", "PXC_AUDIO_PLAY", "mode=disabled local=0 rate=${config.sampleRate} channels=${config.channels}")
            return
        }
        synchronized(lock) {
            if (running) return
            running = true
            worker = Thread({ loop() }, "carlife-audio").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** 投递一帧音频；网络读线程调用，绝不阻塞。 */
    fun submit(frame: ByteArray) {
        if (!config.local || frame.isEmpty()) return
        synchronized(lock) {
            if (!running) return
            queue.addLast(frame)
            while (queue.size > MAX_QUEUE_FRAMES) queue.removeFirst()
            lock.notifyAll()
        }
    }

    /** 停止播放并释放音频焦点、AudioTrack 与解码器。 */
    fun stop() {
        val thread = synchronized(lock) {
            if (!running) return
            running = false
            lock.notifyAll()
            worker
        }
        worker = null
        try {
            // 播放线程自己会在 finally 里释放资源；这里只等它收尾，避免与写音频并发地释放轨道。
            thread?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ------------------------------------------------------------ 播放线程

    private fun loop() {
        try {
            while (running) {
                val frame = nextFrame() ?: break
                when (val route = router.route(frame)) {
                    is CarLifeAudioRouter.Route.Aac -> writeAac(route.data, route.info)
                    is CarLifeAudioRouter.Route.Pcm -> writePcm(route.data)
                    null -> Unit
                }
                report()
            }
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_PLAY", "worker stopped ${error.javaClass.simpleName}:${error.message}")
        } finally {
            release()
        }
    }

    /** 取下一帧；返回 null 表示播放线程该退出了。 */
    private fun nextFrame(): ByteArray? = synchronized(lock) {
        while (running && queue.isEmpty()) {
            try {
                lock.wait(200)
            } catch (_: InterruptedException) {
                return null
            }
        }
        if (!running) return null
        queue.removeFirst()
    }

    // ------------------------------------------------------------ PCM 路径

    private fun writePcm(data: ByteArray) {
        if (data.isEmpty() || released) return
        ensureFocus()
        val target = ensureTrack() ?: return
        var offset = 0
        while (offset < data.size && !released) {
            val chunk = minOf(WRITE_CHUNK, data.size - offset)
            val written = try {
                target.write(data, offset, chunk)
            } catch (error: Exception) {
                log("WARN", "PXC_AUDIO_PLAY", "pcm write failed ${error.javaClass.simpleName}:${error.message}")
                return
            }
            if (written <= 0) {
                log("WARN", "PXC_AUDIO_PLAY", "pcm write returned $written")
                return
            }
            offset += written
            bytesWritten += written
        }
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        return try {
            val mask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val buffer = maxOf(if (minimum > 0) minimum else 0, WRITE_CHUNK * 4)
            val created = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build())
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            created.play()
            track = created
            log("INFO", "PXC_AUDIO_PLAY", "track opened rate=$sampleRate channels=$channels bufferBytes=$buffer")
            created
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_PLAY", "track failed ${error.javaClass.simpleName}:${error.message}")
            null
        }
    }

    private fun dropTrack() {
        val current = track ?: return
        track = null
        try {
            current.pause()
            current.flush()
            current.stop()
        } catch (_: Exception) {
        }
        try {
            current.release()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ AAC 路径

    private fun writeAac(units: List<ByteArray>, info: CarLifeAudioFormat.AdtsInfo?) {
        if (info != null) {
            val rate = info.sampleRate
            val count = info.channels
            if (rate != null && rate != sampleRate) {
                sampleRate = rate
                dropTrack()
                releaseDecoder()
            }
            if (count != null) {
                val wanted = if (count >= 2) 2 else 1
                if (wanted != channels) {
                    channels = wanted
                    dropTrack()
                    releaseDecoder()
                }
            }
        }
        val codec = ensureDecoder(info) ?: return
        for (unit in units) {
            try {
                val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index)
                    if (buffer != null) {
                        buffer.clear()
                        val size = minOf(buffer.remaining(), unit.size)
                        buffer.put(unit, 0, size)
                        ptsUs += frameDurationUs()
                        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
                    }
                }
                drain(codec)
            } catch (error: Exception) {
                log("WARN", "PXC_AUDIO_PLAY", "aac write failed ${error.javaClass.simpleName}:${error.message}")
                releaseDecoder()
                return
            }
        }
    }

    private fun ensureDecoder(info: CarLifeAudioFormat.AdtsInfo?): MediaCodec? {
        decoder?.let { return it }
        return try {
            val format = MediaFormat.createAudioFormat(AAC_MIME, sampleRate, channels)
            // 解码器吃的是裸 AAC，采样率/声道/AOT 通过 csd-0（AudioSpecificConfig）告诉它。
            val asc = info?.let { CarLifeAudioFormat.audioSpecificConfig(it) }
            if (asc != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            }
            val codec = MediaCodec.createDecoderByType(AAC_MIME)
            codec.configure(format, null, null, 0)
            codec.start()
            decoder = codec
            log(
                "INFO",
                "PXC_AUDIO_PLAY",
                "aac decoder started mime=$AAC_MIME rate=$sampleRate channels=$channels csd=${asc != null}",
            )
            codec
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_PLAY", "aac decoder failed ${error.javaClass.simpleName}:${error.message}")
            null
        }
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val count = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                log("INFO", "PXC_AUDIO_PLAY", "aac output format rate=$rate channels=$count")
                if (rate != sampleRate) {
                    sampleRate = rate
                    dropTrack()
                }
                if (count != channels) {
                    channels = if (count >= 2) 2 else 1
                    dropTrack()
                }
                continue
            }
            if (index < 0) continue
            val output = codec.getOutputBuffer(index)
            if (output != null && info.size > 0) {
                val pcm = ByteArray(info.size)
                output.position(info.offset)
                output.get(pcm)
                writePcm(pcm)
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    /** 一帧 AAC 的时长估算（1024 个采样）。 */
    private fun frameDurationUs(): Long = if (sampleRate > 0) 1024L * 1_000_000L / sampleRate else 0L

    private fun releaseDecoder() {
        val current = decoder ?: return
        decoder = null
        try {
            current.stop()
        } catch (_: Exception) {
        }
        try {
            current.release()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ 音频焦点

    /** 真正要出声时才抢焦点：手机这轮若根本不发音频，不该把别的 App 的音乐顶掉。 */
    private fun ensureFocus() {
        if (focusRequested || released) return
        focusRequested = true
        requestFocus()
    }

    private fun requestFocus() {
        try {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setOnAudioFocusChangeListener { change ->
                    log("INFO", "PXC_AUDIO_FOCUS", "change=$change")
                }
                .build()
            val result = manager.requestAudioFocus(request)
            focusRequest = request
            log("INFO", "PXC_AUDIO_FOCUS", "request result=$result")
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_FOCUS", "request failed ${error.javaClass.simpleName}:${error.message}")
        }
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        try {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            manager.abandonAudioFocusRequest(request)
            log("INFO", "PXC_AUDIO_FOCUS", "abandoned")
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_FOCUS", "abandon failed ${error.javaClass.simpleName}:${error.message}")
        }
    }

    // ------------------------------------------------------------ 其它

    private fun report() {
        val now = System.currentTimeMillis()
        if (lastReport == 0L) {
            lastReport = now
            return
        }
        if (now - lastReport < REPORT_INTERVAL_MS) return
        lastReport = now
        log(
            "INFO",
            "PXC_AUDIO_PLAY",
            "mode=${router.mode} rate=$sampleRate channels=$channels bytes=$bytesWritten frames=${router.frames}",
        )
    }

    private fun release() {
        released = true
        dropTrack()
        releaseDecoder()
        abandonFocus()
    }

    companion object {
        private const val AAC_MIME = "audio/mp4a-latm"
        private const val WRITE_CHUNK = 4096
        private const val CODEC_TIMEOUT_US = 5000L
        private const val MAX_QUEUE_FRAMES = 200
        private const val REPORT_INTERVAL_MS = 5_000L
    }
}
