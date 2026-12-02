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
 *
 * v16 修"有数据但听不到声音"：
 *  - 真机 PCM 到达速率 ≈ 97 KB/s，与 48 kHz / 16bit **单声道**（96 KB/s）吻合，
 *    而播放端按立体声建轨（消费 192 KB/s）→ 持续欠载。新增按到达速率推断声道
 *    （CarLifeAudioChannelInference），并保留 pref `carlife_audio_channels` 优先；
 *  - write() 返回 0 不再丢数据：重试 → play() → 重建轨道（CarLifeAudioWriteRetry）；
 *  - 建轨后显式 setVolume(1f)，排除"轨道音量被系统调低"这一类无声。
 *
 * v17 修订（真机反馈"打开播放约 2 秒自动暂停"）：
 *  - pref `carlife_audio_focus` 默认 false：绝不调用 requestAudioFocus，避免顶掉
 *    同机 CarLife 让其自行暂停；显式开启时首次申请一次，失焦后最多恢复一次
 *    （CarLifeAudioFocusPolicy）。
 *
 * v18 防回环与路由取证：
 *  - AudioAttributes 加 ALLOW_CAPTURE_BY_NONE（API 29+），禁止本端输出被采集，
 *    避免与 CarLife 的系统声音采集形成回环；
 *  - 建轨后输出一次 PXC_AUDIO_ROUTE（device/type/id/isSink）；路由到
 *    TYPE_REMOTE_SUBMIX(25) 或名称含 submix/remote/virtual 时输出
 *    WARN PXC_AUDIO_LOOP。不周期性刷日志。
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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.ArrayDeque

/** CarLife 音频播放开关与参数的读取（SharedPreferences("projection")）。 */
internal object CarLifeAudioSettings {
    const val PREFS = "projection"
    const val KEY_LOCAL = "carlife_audio_local"
    const val KEY_RATE = "carlife_audio_rate"
    const val KEY_CHANNELS = "carlife_audio_channels"

    /** v17 修订: 是否申请音频焦点；默认关，避免顶掉同机 CarLife 导致对方暂停。 */
    const val KEY_FOCUS = "carlife_audio_focus"

    /** 读取播放配置；偏好被写坏时回落到默认值。 */
    fun read(context: Context): CarLifeAudioConfig = try {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        CarLifeAudioConfig.normalize(
            local = prefs.getBoolean(KEY_LOCAL, true),
            rate = prefs.getInt(KEY_RATE, CarLifeAudioConfig.DEFAULT_RATE),
            channels = prefs.getInt(KEY_CHANNELS, CarLifeAudioConfig.DEFAULT_CHANNELS),
            // v16: 只有用户显式写过声道 pref 才禁用自动推断。
            channelsExplicit = prefs.contains(KEY_CHANNELS),
            // v17 修订: 默认不抢焦点；显式写 true 才回到旧的焦点申请逻辑。
            focus = prefs.getBoolean(KEY_FOCUS, false),
        )
    } catch (_: Exception) {
        CarLifeAudioConfig()
    }
}

/**
 * CarLife 音频本地播放器。
 *
 * 生命周期：CarLifeSession 创建时 [start]，close() 时 [stop]。
 * 日志：PXC_AUDIO_PLAY（模式/采样率/声道/累计字节，每 5 秒）、PXC_AUDIO_ROUTE
 * （建轨后一次）、PXC_AUDIO_CHANNEL_GUESS、PXC_AUDIO_WRITE_ZERO、PXC_AUDIO_FOCUS。
 */
internal class CarLifeAudioPlayer(
    private val context: Context,
    private val config: CarLifeAudioConfig,
    private val log: (level: String, event: String, detail: String) -> Unit,
) {
    private val router = CarLifeAudioRouter(config.local)
    private val queue = ArrayDeque<ByteArray>()
    private val lock = Object()

    /** v16: 按 PCM 到达速率推断声道（pref 显式指定时不启用）。 */
    private val channelInference = CarLifeAudioChannelInference()

    /** v16: write 返回 0 时的恢复状态机。 */
    private val writeRetry = CarLifeAudioWriteRetry()

    /** 焦点恢复要回到主线程做（焦点回调默认也在主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    @Volatile
    private var released = false
    private var worker: Thread? = null

    @Volatile
    private var track: AudioTrack? = null
    private var decoder: MediaCodec? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusRequested = false

    /** v17 修订: pref 关闭时绝不申请焦点；开启时最多重试一次。 */
    private val focusPolicy = CarLifeAudioFocusPolicy(config.focus)

    /** v17 修订: `PXC_AUDIO_FOCUS skipped` 只记一次。 */
    private var focusSkipLogged = false

    /** v18: 建轨后的 PXC_AUDIO_ROUTE / PXC_AUDIO_LOOP 只输出一次。 */
    private var routeLogged = false

    private var bytesWritten = 0L
    private var lastReport = 0L
    private var sampleRate = config.sampleRate
    private var channels = config.channels
    private var ptsUs = 0L

    /** v16: 声道是否已经定过（速率推断），定过就不再改。 */
    private var channelGuessApplied = false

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
                    is CarLifeAudioRouter.Route.Pcm -> {
                        observeChannelRate(route.data.size)
                        writePcm(route.data)
                    }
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

    // ------------------------------------------------------------ 声道推断

    /** 按 PCM 到达速率推断声道；pref 显式指定或已判定过时不猜。 */
    private fun observeChannelRate(size: Int) {
        if (config.channelsExplicit || channelGuessApplied || released) return
        val guess = channelInference.observe(size, SystemClock.elapsedRealtime(), sampleRate) ?: return
        val reason =
            if (guess.channels == 1) "dataRate<${guess.threshold}" else "dataRate>=${guess.threshold}"
        applyChannelGuess(guess.channels, guess.bytesPerSec, reason)
    }

    /** 采用一次声道判定并重建轨道（下一次 ensureTrack 按新声道建）。 */
    private fun applyChannelGuess(channelsWanted: Int, bytesPerSec: Long, reason: String) {
        channelGuessApplied = true
        channelInference.markDecided()
        val name = if (channelsWanted == 1) "mono" else "stereo"
        log(
            "INFO",
            "PXC_AUDIO_CHANNEL_GUESS",
            "bytesPerSec=$bytesPerSec rate=$sampleRate guess=$name reason=$reason",
        )
        if (channelsWanted != channels) {
            channels = channelsWanted
            dropTrack()
        }
    }

    // ------------------------------------------------------------ PCM 路径

    private fun writePcm(data: ByteArray) {
        if (data.isEmpty() || released) return
        ensureFocus()
        var offset = 0
        while (offset < data.size && !released && running) {
            val target = ensureTrack() ?: return
            val chunk = minOf(WRITE_CHUNK, data.size - offset)
            val written = try {
                target.write(data, offset, chunk)
            } catch (error: Exception) {
                log("WARN", "PXC_AUDIO_PLAY", "pcm write failed ${error.javaClass.simpleName}:${error.message}")
                return
            }
            if (written > 0) {
                writeRetry.onSuccess()
                offset += written
                bytesWritten += written
                continue
            }
            // v16: write 返回 0 不丢数据——重试 → play() → 重建轨道。
            val action = writeRetry.onZero(isPlaying(target))
            log("INFO", "PXC_AUDIO_WRITE_ZERO", "action=${action.name.lowercase()} count=${writeRetry.zeroCount}")
            when (action) {
                CarLifeAudioWriteRetry.Action.RETRY -> sleepQuietly(WRITE_RETRY_SLEEP_MS)
                CarLifeAudioWriteRetry.Action.REPLAY -> replayQuietly(target)
                CarLifeAudioWriteRetry.Action.RECREATE -> dropTrack()
                CarLifeAudioWriteRetry.Action.ABORT -> {
                    log(
                        "WARN",
                        "PXC_AUDIO_PLAY",
                        "pcm write gives up dropped=${data.size - offset} " +
                            "state=${playStateName(target)}",
                    )
                    return
                }
            }
        }
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        return try {
            val mask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val buffer = maxOf(if (minimum > 0) minimum else 0, WRITE_CHUNK * 4)
            // v18: 禁止本端输出被采集，避免与 CarLife 的系统声音采集形成回环。
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                attributes.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }
            val created = AudioTrack.Builder()
                .setAudioAttributes(attributes.build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build())
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            // v16: 显式拉满轨道音量，排除"轨道音量被系统调低"这一类无声。
            created.setVolume(1f)
            created.play()
            track = created
            log("INFO", "PXC_AUDIO_PLAY", "track opened rate=$sampleRate channels=$channels bufferBytes=$buffer")
            // v18: 建轨后记录一次实际路由设备与回环风险。
            logRoute(created)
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

    private fun isPlaying(target: AudioTrack): Boolean = try {
        target.playState == AudioTrack.PLAYSTATE_PLAYING
    } catch (_: Exception) {
        false
    }

    private fun playStateName(target: AudioTrack): String = try {
        when (target.playState) {
            AudioTrack.PLAYSTATE_PLAYING -> "PLAYING"
            AudioTrack.PLAYSTATE_PAUSED -> "PAUSED"
            else -> "STOPPED"
        }
    } catch (_: Exception) {
        "RELEASED"
    }

    private fun replayQuietly(target: AudioTrack) {
        try {
            target.play()
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_PLAY", "replay failed ${error.javaClass.simpleName}:${error.message}")
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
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

    /**
     * 真正要出声时才考虑焦点。
     *
     * v17 修订：pref `carlife_audio_focus` 默认关闭——同机 CarLife 会因本端抢焦点
     * 自行暂停（表现为“打开播放约 2 秒自动暂停”，随后 MEDIA 只剩静音帧），所以默认
     * 绝不调用 requestAudioFocus；显式开启时也只在首次申请一次，失焦后最多恢复一次。
     */
    private fun ensureFocus() {
        if (focusRequested || released) return
        focusRequested = true
        when (focusPolicy.onPlaybackStarted()) {
            CarLifeAudioFocusPolicy.Decision.SKIP_PREF_OFF -> {
                if (!focusSkipLogged) {
                    focusSkipLogged = true
                    log("INFO", "PXC_AUDIO_FOCUS", "skipped reason=pref-off")
                }
            }
            CarLifeAudioFocusPolicy.Decision.REQUEST -> requestFocus()
            CarLifeAudioFocusPolicy.Decision.GIVE_UP -> Unit
        }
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
                    onFocusChange(change)
                }
                .build()
            val result = manager.requestAudioFocus(request)
            focusRequest = request
            log("INFO", "PXC_AUDIO_FOCUS", "request result=$result")
        } catch (error: Exception) {
            log("WARN", "PXC_AUDIO_FOCUS", "request failed ${error.javaClass.simpleName}:${error.message}")
        }
    }

    /** v17 修订: 焦点丢失后的恢复。LOSS / LOSS_TRANSIENT 合计最多重试一次；DUCK 不降音量。 */
    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> ensureTrackPlaying()
            AudioManager.AUDIOFOCUS_LOSS -> scheduleFocusRecovery("loss", FOCUS_LOSS_RETRY_MS)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> scheduleFocusRecovery("transient", FOCUS_TRANSIENT_RETRY_MS)
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK：只记日志（上面已记），不降低音量。
        }
    }

    private fun scheduleFocusRecovery(reason: String, delayMs: Long) {
        when (focusPolicy.onFocusLost()) {
            CarLifeAudioFocusPolicy.Decision.REQUEST -> mainHandler.postDelayed({
                if (!running || released) return@postDelayed
                log("INFO", "PXC_AUDIO_FOCUS", "re-request reason=$reason")
                requestFocus()
                ensureTrackPlaying()
            }, delayMs)
            CarLifeAudioFocusPolicy.Decision.GIVE_UP -> log(
                "INFO",
                "PXC_AUDIO_FOCUS",
                "give-up reason=$reason attempts=${focusPolicy.requestCount}",
            )
            CarLifeAudioFocusPolicy.Decision.SKIP_PREF_OFF -> Unit
        }
    }

    /** 焦点恢复后确保轨道仍在 PLAYING（不在就 play()，write 0 的自愈也依赖这一点）。 */
    private fun ensureTrackPlaying() {
        val target = track ?: return
        if (!isPlaying(target)) replayQuietly(target)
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

    // ------------------------------------------------------------ 路由诊断

    /**
     * v18: 输出实际路由（整个播放器生命周期只输出一次）。
     *
     * type=25（TYPE_REMOTE_SUBMIX）或产品名含 submix/remote/virtual 时追加
     * WARN PXC_AUDIO_LOOP：输出疑似被路由到采集链路，形成回环 → 无声。
     */
    private fun logRoute(target: AudioTrack) {
        if (routeLogged) return
        routeLogged = true
        val device = try {
            target.routedDevice
        } catch (_: Exception) {
            null
        }
        val detail = device?.let {
            "device=${it.productName} type=${it.type} id=${it.id} isSink=${it.isSink}"
        } ?: "device=none"
        log("INFO", "PXC_AUDIO_ROUTE", detail)
        if (device != null &&
            CarLifeAudioRoutePolicy.riskOf(device.type, device.productName?.toString()) ==
            CarLifeAudioRoutePolicy.Risk.LOOP_SUSPECT
        ) {
            log("WARN", "PXC_AUDIO_LOOP", "suspected reason=routed-to-capture-sink")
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
        mainHandler.removeCallbacksAndMessages(null)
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

        /** v16: write 返回 0 的原地重试间隔。 */
        private const val WRITE_RETRY_SLEEP_MS = 5L

        /** v16: 焦点 LOSS 后的重新请求延迟。 */
        private const val FOCUS_LOSS_RETRY_MS = 1_500L

        /** v16: 焦点 LOSS_TRANSIENT 后的重新请求延迟。 */
        private const val FOCUS_TRANSIENT_RETRY_MS = 3_000L
    }
}
