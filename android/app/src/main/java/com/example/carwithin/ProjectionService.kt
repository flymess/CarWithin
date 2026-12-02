package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    val logs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    private var route: P2pController.Route? = null
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var foreground = false
    private var autoOutput = false
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        mutableState.update {
            it.copy(fps = settings.getInt("fps", 20).takeIf { fps -> fps in listOf(20, 25, 30) } ?: 20,
                model = savedModel ?: it.model)
        }
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) {
                if (next != route) stopOutput()
                route = next
                mutableState.update { it.copy(
                    connected = next != null,
                    connecting = false,
                    connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
                    output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                ) }
                if (next != null) {
                    val key = state.value.model.name
                    settings.edit().putString("target_name_" + key, next.target().name())
                        .putString("target_mac_" + key, next.target().mac()).apply()
                    if (autoOutput) startOutput(false)
                }
            }
            override fun connectionStatus(message: String, connecting: Boolean) {
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopOutput()
            stopCarLife()
        }
        return START_NOT_STICKY
    }

    internal fun scan() = p2p.scan()

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null) return
        mutableState.update { it.copy(model = model) }
        settings.edit().putString("model", model.name).apply()
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess { p2p.connect(it, false) }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() = p2p.disconnect()

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false, fallbackSource: Boolean = false) {
        if (source != null) return
        if (state.value.testPattern) stopOutput()
        keepRunning()
        val isPxc = state.value.model.profile.transport() == StreamProfile.Transport.PXC
        var sourceWidth = InstrumentOutput.WIDTH
        var sourceHeight = InstrumentOutput.HEIGHT
        if (isPxc && !fallbackSource) {
            // The CarLife source only has to match the canvas the dashboard negotiates
            // (800x480 in practice); asking for more just makes CarLife encode slower.
            sourceWidth = PxcSettings.sourceWidth(this)
            sourceHeight = PxcSettings.sourceHeight(this)
            val request = "PXC_SOURCE_REQ requested=${sourceWidth}x${sourceHeight} fallback=$fallbackSource"
            record(request)
            VogeDiagLogger.get(this).log("INFO", "PXC_SOURCE_REQ", request)
        }
        val session = CarLifeSession(state.value.fps, sourceWidth, sourceHeight)
        source = session
        autoOutput = withInstrument
        session.attach(previewSurface)
        mutableState.update { it.copy(carLifeRunning = true, source = "等待 Car+ 的本机 CarLife 连接") }
        receiver.execute { session.link.connect(45_000) }
        if (autoOutput) prepareInstrument(canReconnect)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                if (!fallbackSource && sourceWidth != InstrumentOutput.WIDTH) {
                    // The head unit refused the bigger canvas; go back to the known 848x480.
                    val resume = autoOutput
                    record("CarLife 无首帧，回退到 ${InstrumentOutput.WIDTH}×${InstrumentOutput.HEIGHT} 源分辨率重连")
                    VogeDiagLogger.get(this).log("WARN", "PXC_SOURCE_FALLBACK", "requested=${sourceWidth}x${sourceHeight} fallback=${InstrumentOutput.WIDTH}x${InstrumentOutput.HEIGHT}")
                    finishSource(session, "回退源分辨率重连")
                    startCarLife(resume, canReconnect, fallbackSource = true)
                    return@postDelayed
                }
                receiver.execute { session.link.requestKeyframe() }
            }
        }, 50_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                finishSource(session, "等待 CarLife 首帧超时，请检查 Car+ 版本和车联界面")
            }
        }, 75_000)
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        val model = state.value.model
        if (model.profile.transport() == StreamProfile.Transport.PXC) {
            startOutput(false)
            return
        }
        if (route != null) {
            startOutput(false)
            return
        }
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (name != null && mac != null && model.matches(name)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            state.value.connecting -> "等待连接仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        autoOutput = false
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, source = message) }
        record(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(testPattern: Boolean) {
        val settings = state.value
        val model = settings.model
        val isPxc = model.profile.transport() == StreamProfile.Transport.PXC
        val target = route
        if (!isPxc && target == null) return
        if ((!testPattern && source == null) || output != null) return
        keepRunning()
        lateinit var session: InstrumentOutput
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
        } else model.profile
        var failed: String? = null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview,
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = {
                main.post {
                    if (output === session) stopOutput(failed ?: "仪表投屏会话已结束")
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = if (testPattern) "正在发送动态测试图" else "等待 CarLife 画面",
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        stopOutput()
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        session.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        mutableState.update { it.copy(logs = (listOf(message) + it.logs).take(30)) }
    }

    /** 写诊断日志：logcat + VogeDiagLogger（可从任意线程调用）。 */
    private fun diag(level: String, event: String, detail: String) {
        android.util.Log.i("CarWithin", "$event | $detail")
        VogeDiagLogger.get(this).log(level, event, detail)
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(fps: Int, sourceWidth: Int, sourceHeight: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, sourceWidth, sourceHeight, fps)
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var decodedCount = 0L
        private var decodeTimeMsTotal = 0.0
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var statsLastReceived = 0L
        private var statsLastRendered = 0L
        private var statsLastDecoded = 0L
        private var statsLastDecodeMs = 0.0
        private var width = InstrumentOutput.WIDTH
        private var height = InstrumentOutput.HEIGHT
        private var lastPts = 0L
        private var lastReport = 0L
        private var lastStatsReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        /** v15: CarLife 音频取证与本机播放。 */
        private val audioRx = CarLifeAudioRx()
        private var audioPlayer: CarLifeAudioPlayer? = null
        private var audioNoneLogged = false
        private var audioWatchScheduled = false

        init {
            val audioConfig = CarLifeAudioSettings.read(this@ProjectionService)
            val player = CarLifeAudioPlayer(this@ProjectionService, audioConfig) { level, event, detail ->
                diag(level, event, detail)
            }
            audioPlayer = player
            player.start()
            link.setAudioListener { channel, messageId, payload, raw, decrypted, timestamp ->
                onAudioPacket(channel, messageId, payload, raw, decrypted, timestamp)
            }
        }

        /** 音频帧：先投给播放器，再按采样策略记一行 PXC_AUDIO_RX。 */
        private fun onAudioPacket(
            channel: String,
            messageId: Int,
            payload: ByteArray,
            raw: ByteArray,
            decrypted: Boolean,
            timestamp: Int,
        ) {
            audioPlayer?.submit(payload)
            val line = audioRx.onPacket(channel, messageId, payload, raw, decrypted, timestamp) ?: return
            diag("INFO", "PXC_AUDIO_RX", line)
        }

        /** 首帧之后仍收不到任何音频帧时，写一行 PXC_AUDIO_NONE。 */
        private fun scheduleAudioWatch() {
            if (audioWatchScheduled) return
            audioWatchScheduled = true
            main.postDelayed({
                if (closed || audioRx.totalFrames > 0L) return@postDelayed
                audioNoneLogged = true
                diag(
                    "WARN",
                    "PXC_AUDIO_NONE",
                    "no MEDIA/TTS/VR frame within ${AUDIO_NONE_TIMEOUT_MS}ms after first video frame " +
                        "channels=0 note=needs-capability-negotiation",
                )
            }, AUDIO_NONE_TIMEOUT_MS)
        }

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            dispatch { mutableState.update { it.copy(width = width, height = height) } }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            val decodeStart = SystemClock.elapsedRealtime()
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                    scheduleAudioWatch()
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                decodedCount++
                decodeTimeMsTotal += (SystemClock.elapsedRealtime() - decodeStart).toDouble()
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        override fun onClosed(reason: String) = dispatch { finishSource(this, reason) }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
            reportStats(now, actualWidth, actualHeight)
        }

        /**
         * v13: one line every 5 s so the next real-car run can tell "CarLife sends too few
         * frames" (received low) apart from "our decode is too slow" (decodeMsAvg high).
         */
        private fun reportStats(now: Long, actualWidth: Int, actualHeight: Int) {
            if (lastStatsReport == 0L) {
                lastStatsReport = now
                statsLastReceived = received
                statsLastRendered = surfaceDecoder.framesRendered
                statsLastDecoded = decodedCount
                statsLastDecodeMs = decodeTimeMsTotal
                return
            }
            val duration = now - lastStatsReport
            if (duration < STATS_INTERVAL_MS) return
            val rendered = surfaceDecoder.framesRendered
            val receivedFps = (received - statsLastReceived) * 1000.0 / duration
            val renderedFps = (rendered - statsLastRendered) * 1000.0 / duration
            val decodedFps = (decodedCount - statsLastDecoded) * 1000.0 / duration
            val decodeMsAvg = if (decodedCount > statsLastDecoded) {
                (decodeTimeMsTotal - statsLastDecodeMs) / (decodedCount - statsLastDecoded)
            } else {
                0.0
            }
            val line = String.format(
                java.util.Locale.ROOT,
                "PXC_CARLIVE_STATS received=%.1f decoded=%.1f renderedFps=%.1f sourceFps=%d width=%d height=%d decodeMsAvg=%.2f",
                receivedFps,
                decodedFps,
                renderedFps,
                state.value.fps,
                actualWidth,
                actualHeight,
                decodeMsAvg,
            )
            lastStatsReport = now
            statsLastReceived = received
            statsLastRendered = rendered
            statsLastDecoded = decodedCount
            statsLastDecodeMs = decodeTimeMsTotal
            android.util.Log.i("CarWithinPreview", line)
            VogeDiagLogger.get(this@ProjectionService).log("INFO", "PXC_CARLIVE_STATS", line)
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            audioPlayer?.stop()
            audioPlayer = null
            if (audioRx.totalFrames > 0L) {
                diag("INFO", "PXC_AUDIO_PLAY", "session closed summary=${audioRx.summary()}")
            } else if (!audioNoneLogged) {
                audioNoneLogged = true
                diag(
                    "WARN",
                    "PXC_AUDIO_NONE",
                    "session closed without any MEDIA/TTS/VR frame summary=${audioRx.summary()} " +
                        "note=needs-capability-negotiation",
                )
            }
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
        /** v13: how often the CarLife throughput line is emitted. */
        private const val STATS_INTERVAL_MS = 5_000L

        /** v15: 首帧之后等这么久还没有音频帧，就写 PXC_AUDIO_NONE。 */
        private const val AUDIO_NONE_TIMEOUT_MS = 15_000L
    }
}
