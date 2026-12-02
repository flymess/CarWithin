/*
 * Protocol facts re-implemented from App/PxcConnection.swift (GPL-3.0, same repository).
 * No upstream AGPL source copied.
 */
package com.example.carwithin

import android.content.Context
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class PxcSession(
    private val context: Context,
    private val logger: VogeDiagLogger,
    private val manualIp: String?,
    private val onLog: (String) -> Unit,
) {
    data class MediaSize(val width: Int, val height: Int, val fps: Int)

    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "pxc-session").apply { isDaemon = true } }
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val running = AtomicBoolean(false)
    private val configured = AtomicBoolean(false)
    private val mediaStarted = AtomicBoolean(false)
    private val frameRequested = AtomicBoolean(false)
    private val frameLock = Object()
    private val ready = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>(null)
    private val negotiated = AtomicReference(MediaSize(800, 384, 30))
    private val videoSocket = AtomicReference<Socket?>(null)
    private val controlSocket = AtomicReference<Socket?>(null)
    private val dataSocket = AtomicReference<Socket?>(null)
    @Volatile private var controlOutput: OutputStream? = null
    @Volatile private var dataOutput: OutputStream? = null
    /** Set on media command 112: the dashboard cleared its stale frames and wants a fresh IDR. */
    private val freshIdrResetRequested = AtomicBoolean(false)
    /** Relay ports (from 0x104a0) we already listen on, so we never bind twice. */
    private val relayPorts = CopyOnWriteArrayList<Int>()
    private val framesSent = AtomicInteger(0)
    private val lastFrameAt = AtomicLong(0L)
    /** v9: keeps aux 114 / heartbeats out of the per-line log; everything else stays. */
    private val logSampler = PxcLogSampler()
    private val stopOwner: () -> Unit = { stopInternal(clearActiveOwner = this@PxcSession.stopOwner) }
    /** v11: retries spent waiting for the dashboard; shared with MirrorSession's status line. */
    private val dashboardRetries = AtomicInteger(0)
    @Volatile private var identity: PxcIdentity? = null
    @Volatile private var huid: String? = null
    @Volatile private var targetIp: String = ""
    @Volatile private var mediaReadyAtMs: Long = 0L
    @Volatile private var lastControlCmd: String = "-"
    @Volatile private var lastAuxCmd: String = "-"

    val isRunning: Boolean get() = running.get()
    fun negotiatedSize(): MediaSize = negotiated.get()
    fun sentFrames(): Int = framesSent.get()
    fun lastTarget(): String = targetIp
    fun waitRetries(): Int = dashboardRetries.get()
    fun mediaReadyElapsedMs(): Long {
        val t = mediaReadyAtMs
        if (t <= 0L) return -1L
        return System.currentTimeMillis() - t
    }
    fun lastControlCmdStr(): String = lastControlCmd
    fun lastAuxCmdStr(): String = lastAuxCmd

    /**
     * Starts the listeners and the single background connect worker.
     *
     * v11: this neither waits for the dashboard nor treats its absence as a startup
     * failure. Only local setup errors (identity, port binding) fail the start; otherwise
     * MirrorSession keeps the CarLife source/preview alive while [awaitMediaReady] waits.
     */
    fun start(localIp: String) {
        check(running.compareAndSet(false, true)) { "PXC session already running" }
        registerActive(stopOwner)
        logger.log("INFO", "PXC_START", "启动 PXC 会话，localIp=$localIp manualIp=${manualIp.orEmpty()}")
        note("INFO", "PXC", "启动 PXC 会话")
        try {
            identity = PxcIdentity.get(context)
            startListeners(localIp)
            pool.execute { keepaliveLoop() }
            // v11: one worker owns target resolution, probing and the retry backoff. The
            // listeners above are opened once, so a retry never creates a second set.
            pool.execute { connectLoop() }
        } catch (e: Throwable) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val msg = e.message ?: e.javaClass.simpleName
            logger.log("ERROR", "PXC_START_FAIL", "${e.javaClass.simpleName}: $msg")
            note("ERROR", "FAIL", "PXC 启动失败: $msg")
            // Keep failure visible; stop resources but don't mask original error.
            try { stopInternal(clearActiveOwner = stopOwner) } catch (_: Exception) {}
            throw when (e) {
                is IOException -> e
                else -> IOException("PXC 启动失败: $msg", e)
            }
        }
    }

    /**
     * Waits up to [timeoutMs] for the dashboard session to be fully ready: dataStart
     * handshake plus the reverse-connected video socket.
     *
     * v11: false means timeout/stop/genuine failure, not "dashboard absent is fatal".
     * The caller keeps calling this (or [isMediaReady]) until the user stops or the
     * dashboard appears; [checkHealth] still surfaces real link failures.
     */
    fun awaitMediaReady(timeoutMs: Long): Boolean {
        if (isMediaReady()) return true
        if (!running.get() || failure.get() != null) return false
        return try {
            ready.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS) &&
                isMediaReady() && running.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun startListeners(localIp: String) {
        val ports = intArrayOf(PxcProtocol.PORT_CONTROL, PxcProtocol.PORT_MEDIA, PxcProtocol.PORT_VIDEO)
        for (port in ports) {
            val server = bindWithRetry(port)
            servers.add(server)
            logger.log("INFO", "PXC_LISTEN", "监听 0.0.0.0:$port 成功")
            note("INFO", "LISTEN", "监听 TCP $port 成功")
            pool.execute { acceptLoop(server, port) }
        }
    }

    private fun bindWithRetry(port: Int): ServerSocket {
        var lastErr: Exception? = null
        for (attempt in 1..10) {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                try {
                    server.bind(InetSocketAddress(Inet4Address.getByName("0.0.0.0"), port))
                } catch (e: Exception) {
                    runCatching { server.close() }
                    throw e
                }
                if (attempt > 1) {
                    logger.log("INFO", "PXC_BIND_RETRY", "port=$port 第${attempt}次重试绑定成功")
                    note("INFO", "LISTEN", "TCP $port 第${attempt}次重试绑定成功")
                }
                return server
            } catch (e: Exception) {
                lastErr = e
                val isAddrInUse = e is BindException || e is SocketException ||
                    (e.message ?: "").contains("EADDRINUSE", ignoreCase = true) ||
                    (e.message ?: "").contains("Address already in use", ignoreCase = true)
                logger.log("WARN", "PXC_BIND_RETRY", "port=$port 第${attempt}/10次绑定失败 addrInUse=$isAddrInUse err=${e.javaClass.simpleName}: ${e.message}")
                note("WARN", "LISTEN", "TCP $port 绑定失败(${attempt}/10): ${e.message}")
                if (!isAddrInUse || attempt >= 10) break
                try { Thread.sleep(250) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        }
        val msg = "端口 $port 绑定失败: ${lastErr?.message ?: "unknown"}。" +
            "请退出咕咕行/其他投屏App，或稍等几秒后重试；若仍失败请重启手机热点或重启 App。"
        throw IOException(msg, lastErr)
    }

    private fun acceptLoop(server: ServerSocket, port: Int) {
        while (running.get() && !server.isClosed) {
            try {
                val socket = server.accept()
                sockets.add(socket)
                socket.tcpNoDelay = true
                val remote = socket.inetAddress?.hostAddress ?: "?"
                logger.log("INFO", "PXC_ACCEPT", "TCP$port <- $remote:${socket.port}")
                note("INFO", "ACCEPT", "仪表反连 TCP$port $remote")
                when (port) {
                    PxcProtocol.PORT_VIDEO -> {
                        val old = videoSocket.getAndSet(socket)
                        old?.let { runCatching { it.close() }; sockets.remove(it) }
                    }
                    PxcProtocol.PORT_CONTROL -> controlSocket.set(socket)
                    PxcProtocol.PORT_MEDIA -> dataSocket.set(socket)
                }
                pool.execute { serve(socket, port, remote) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (e: SocketException) {
                if (running.get()) logger.log("WARN", "PXC_ACCEPT", "TCP$port accept 结束: ${e.message}")
                break
            } catch (e: Exception) {
                if (running.get()) {
                    logger.log("ERROR", "PXC_ACCEPT", "TCP$port accept 异常: ${e.javaClass.simpleName}: ${e.message}")
                    fail(e)
                }
                break
            }
        }
    }

    private fun serve(socket: Socket, port: Int, remote: String) {
        try {
            socket.soTimeout = 0
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            if (port == PxcProtocol.PORT_CONTROL) {
                controlOutput = output
                serveControl(input, output, remote)
            } else {
                if (port == PxcProtocol.PORT_MEDIA) dataOutput = output
                serveAux(input, output, port, remote)
            }
        } catch (_: EOFException) {
            logClose("INFO", "EOF", port, remote)
        } catch (e: InterruptedException) {
            // stopInternal() interrupted this worker: end quietly, never let it reach the pool.
            Thread.currentThread().interrupt()
        } catch (_: SocketException) {
            if (running.get()) logClose("INFO", "socket-closed", port, remote)
        } catch (e: Exception) {
            logger.log(
                "WARN", "PXC_LINK",
                "TCP$port $remote: ${e.javaClass.simpleName}: ${e.message} | ${closeContext()}"
            )
            if (running.get()) fail(e)
        } finally {
            runCatching { socket.close() }
            sockets.remove(socket)
            if (port == PxcProtocol.PORT_CONTROL) {
                if (controlSocket.compareAndSet(socket, null)) controlOutput = null
            } else if (port == PxcProtocol.PORT_MEDIA) {
                if (dataSocket.compareAndSet(socket, null)) dataOutput = null
            }
        }
    }

    /** Timing context for any close path: how long after media ready the dashboard gave up. */
    private fun closeContext(): String {
        val sinceReady = mediaReadyElapsedMs()
        val since = if (sinceReady < 0) "sinceMediaReadyMs=not-ready" else "sinceMediaReadyMs=$sinceReady"
        return "$since framesSent=${framesSent.get()} lastCtrlCmd=$lastControlCmd lastAuxCmd=$lastAuxCmd target=$targetIp"
    }

    private fun logClose(level: String, reason: String, port: Int, remote: String) {
        logger.log(level, "PXC_CLOSE", "TCP$port $remote reason=$reason | ${closeContext()}")
        note("WARN", "CLOSE", "仪表断开 TCP$port ($reason) ${closeContext()}")
    }

    private fun serveControl(input: java.io.InputStream, output: OutputStream, remote: String) {
        while (running.get()) {
            val frame = PxcProtocol.readControl(input)
            val cmd = hex32(frame.command)
            lastControlCmd = cmd
            val sample = logSampler.onFrame(frame.command)
            val logThis = sample.log
            val payloadText = if (logThis) PxcProtocol.payloadText(frame.payload) else ""
            if (logThis) {
                val sampled = if (sample.count > 0) " sampled=#${sample.count}" else ""
                logger.log("INFO", "PXC_CTRL_RX", "from=$remote cmd=$cmd id=${frame.identifier} len=${frame.payload.size} json=${payloadText.take(500)}$sampled")
            }
            when (frame.command) {
                PxcProtocol.CMD_CHANNEL_CONTROL, PxcProtocol.CMD_CHANNEL_DATA,
                PxcProtocol.CMD_QUERY_SPEED, PxcProtocol.CMD_HEARTBEAT -> {
                    val ack = PxcProtocol.ackCommand(frame.command)
                    writeControl(output, ack, frame.identifier, ByteArray(0))
                    if (logThis) logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=$cmd action=empty-ack replied=true ackCmd=${hex32(ack)} id=${frame.identifier} bytes=0")
                }
                PxcProtocol.CMD_CLIENT_INFO -> handleClientInfo(output, frame)
                PxcProtocol.CMD_CHECK_SN -> handleCheckSn(output, frame)
                PxcProtocol.CMD_TIME_REQUEST -> handleTimeRequest(output, frame)
                else -> {
                    if (frame.command == 0x104a0) {
                        handleExtensionNotify104a0(output, frame, cmd, payloadText)
                    } else if (PxcProtocol.isNoReply(frame.command)) {
                        // iOS: `continue` — never answer, avoid a reply loop.
                        if (logThis) logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=$cmd action=no-reply replied=false id=${frame.identifier} bytes=${frame.payload.size}")
                    } else if (PxcProtocol.isExtensionNotification(frame.command)) {
                        val ack = PxcProtocol.ackCommand(frame.command)
                        writeControl(output, ack, frame.identifier, ByteArray(0))
                        if (logThis) logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=$cmd action=extension-notify-ack replied=true ackCmd=${hex32(ack)} id=${frame.identifier} bytes=0 payload=${payloadText.take(200)}")
                    } else if (PxcProtocol.EXTRA_EMPTY_ACK_COMMANDS.contains(frame.command)) {
                        val ack = PxcProtocol.ackCommand(frame.command)
                        writeControl(output, ack, frame.identifier, ByteArray(0))
                        if (logThis) logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=$cmd action=empty-ack replied=true ackCmd=${hex32(ack)} id=${frame.identifier} bytes=0")
                    } else {
                        if (logThis) logger.log("WARN", "PXC_CTRL_UNKNOWN", "cmd=$cmd len=${frame.payload.size} id=${frame.identifier} hex=${PxcProtocol.hex(frame.payload, 128)} json=${payloadText.take(300)}")
                        if (logThis) logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=$cmd action=unknown replied=false id=${frame.identifier} bytes=${frame.payload.size}")
                    }
                }
            }
        }
    }

    private fun handleExtensionNotify104a0(
        output: OutputStream,
        frame: PxcProtocol.ControlFrame,
        cmd: String,
        payloadText: String,
    ) {
        val obj = PxcProtocol.payloadJson(frame.payload)
        val ctrlPort = obj?.optInt("ctrlPort", -1) ?: -1
        val dataPort = obj?.optInt("dataPort", -1) ?: -1
        val userName = obj?.optString("userName", "") ?: ""
        val pwd = obj?.optString("pwd", "") ?: ""
        val pwdLen = pwd.length
        val pwdHead16 = pwd.take(16).replace('\n', ' ')
        logger.log(
            "INFO",
            "PXC_RELAY_PROBE",
            "0x104a0 parsed id=${frame.identifier} ctrlPort=$ctrlPort dataPort=$dataPort userName=${userName.take(80)} pwdLen=$pwdLen pwdHead16=$pwdHead16 rawJson=${payloadText.take(400)}"
        )
        note("INFO", "RELAY", "0x104a0 ctrlPort=$ctrlPort dataPort=$dataPort user=$userName pwdLen=$pwdLen")

        // v3-correct behaviour: still ack with command+1 and the original identifier.
        val ack = PxcProtocol.ackCommand(frame.command)
        writeControl(output, ack, frame.identifier, ByteArray(0))
        logger.log(
            "INFO",
            "PXC_CTRL_HANDLED",
            "cmd=$cmd action=extension-notify-ack replied=true ackCmd=${hex32(ack)} id=${frame.identifier} bytes=0 payload=${payloadText.take(200)}"
        )

        // Relay channel: the dashboard hands us the ports it expects US to listen on.
        // v4 connected to them actively and always got ECONNREFUSED, so v5 listens instead.
        val probeEnabled = try {
            context.getSharedPreferences("voge_pxc", Context.MODE_PRIVATE)
                .getBoolean(KEY_RELAY_PROBE, true)
        } catch (_: Exception) {
            true
        }
        if (!probeEnabled) {
            logger.log("INFO", "PXC_RELAY_LISTEN", "relay listen disabled (prefs $KEY_RELAY_PROBE=false) ctrlPort=$ctrlPort dataPort=$dataPort")
            return
        }
        if (ctrlPort in 1..65535) listenRelayPort(ctrlPort, "ctrl")
        if (dataPort in 1..65535) listenRelayPort(dataPort, "data")
    }

    /**
     * Listen locally on a dashboard relay port and only record whether the dashboard
     * connects back. Never writes a byte and never guesses the relay protocol.
     */
    private fun listenRelayPort(port: Int, label: String) {
        if (relayPorts.contains(port)) {
            logger.log("INFO", "PXC_RELAY_LISTEN", "port=$port ok=skipped label=$label reason=already-listening")
            return
        }
        pool.execute {
            var server: ServerSocket? = null
            try {
                val created = ServerSocket()
                created.reuseAddress = true
                try {
                    created.bind(InetSocketAddress(Inet4Address.getByName("0.0.0.0"), port))
                } catch (e: Exception) {
                    runCatching { created.close() }
                    throw e
                }
                server = created
                relayPorts.add(port)
                servers.add(created)
                logger.log("INFO", "PXC_RELAY_LISTEN", "port=$port ok=true label=$label")
                note("INFO", "RELAY", "监听中继端口 $port ($label)")
                while (running.get() && !created.isClosed) {
                    val socket = try {
                        created.accept()
                    } catch (e: SocketException) {
                        break
                    }
                    sockets.add(socket)
                    val remote = socket.inetAddress?.hostAddress ?: "?"
                    logger.log("INFO", "PXC_RELAY_ACCEPT", "port=$port remote=$remote:${socket.port} label=$label")
                    note("INFO", "RELAY", "仪表反连 $port ($remote)")
                    pool.execute { observeRelay(socket, port, remote) }
                }
            } catch (e: Exception) {
                logger.log(
                    "WARN", "PXC_RELAY_LISTEN",
                    "port=$port ok=false label=$label ${e.javaClass.simpleName}: ${e.message}"
                )
                note("WARN", "RELAY", "监听 $port 失败: ${e.message}")
            } finally {
                relayPorts.remove(port)
                server?.let { runCatching { it.close() } }
            }
        }
    }

    /** Read-only observation of an accepted relay connection; never writes a byte. */
    private fun observeRelay(socket: Socket, port: Int, remote: String) {
        var reads = 0
        var total = 0
        try {
            socket.soTimeout = 1000
            val input = socket.getInputStream()
            val buffer = ByteArray(256)
            while (running.get() && !socket.isClosed) {
                val n = try {
                    input.read(buffer)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                if (n < 0) {
                    logger.log("INFO", "PXC_RELAY_ACCEPT", "port=$port remote=$remote eof=true bytes=$total")
                    break
                }
                if (n <= 0) continue
                total += n
                reads++
                if (reads <= 5 || reads % 50 == 0) {
                    logger.log(
                        "INFO", "PXC_RELAY_ACCEPT",
                        "port=$port remote=$remote rx=$n total=$total hex=${PxcProtocol.hex(buffer.copyOf(n), n)}"
                    )
                }
            }
        } catch (e: Exception) {
            logger.log("INFO", "PXC_RELAY_ACCEPT", "port=$port remote=$remote read ended: ${e.javaClass.simpleName}: ${e.message} bytes=$total")
        } finally {
            sockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun handleTimeRequest(output: OutputStream, frame: PxcProtocol.ControlFrame) {
        val now = System.currentTimeMillis()
        val zone = java.util.TimeZone.getDefault()
        val offsetMs = zone.getOffset(now).toLong()
        val payload = PxcProtocol.buildTimePayload(now, zone)
        writeControl(output, PxcProtocol.CMD_TIME_ACK, frame.identifier, payload)
        logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=0x10450 action=time-ack replied=true ackCmd=0x10451 id=${frame.identifier} bytes=${payload.size} time=$now tz=${zone.id} offsetMs=$offsetMs")
        logger.log("INFO", "PXC_TIME_TX", "0x10451 sent time=$now currentTime=${now + offsetMs} currentTimeZone=${zone.id} json=${PxcProtocol.payloadText(payload)}")
    }

    private fun handleClientInfo(output: OutputStream, frame: PxcProtocol.ControlFrame) {
        val obj = PxcProtocol.payloadJson(frame.payload) ?: run {
            logger.log("WARN", "PXC_IDENTITY", "clientInfo not JSON: ${PxcProtocol.payloadText(frame.payload).take(200)}")
            return
        }
        val name = obj.optString("HUName", obj.optString("huName", "-"))
        val dashboardHuid = obj.optString("HUID", obj.optString("huid", ""))
        if (dashboardHuid.isBlank()) throw IOException("仪表 clientInfo 缺少 HUID")
        val id = identity ?: throw IOException("PXC identity not loaded")
        val signature = id.signHuid(dashboardHuid)
        val verified = id.verifyHuid(dashboardHuid, signature)
        logger.log("INFO", "PXC_IDENTITY", "HUName=$name HUID=$dashboardHuid channel=${obj.opt("channel")} flavor=${obj.opt("flavor")} signVerify=$verified")
        val reply = JSONObject()
            .put("pxcVersion", "1.0.2")
            .put("phoneUUID", id.phoneId)
            .put("phoneBrand", PxcIdentity.deviceBrand())
            .put("phoneModel", PxcIdentity.deviceModel())
            .put("phoneOsVersion", PxcIdentity.osVersion())
            .put("phoneOs", "Android")
            .put("package", context.packageName)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("token", 0)
            .put("pubkey", id.publicKeySpkiBase64())
            .put("encryptedHUID", signature)
            .put("bluetoothName", "CarWithin")
            .put("supportH264IFrame", true)
            .put("supportFunction", 0)
            .put("appVersionFingerPrint", "carwithin")
        writeControl(output, PxcProtocol.ackCommand(frame.command), frame.identifier, reply.toString().toByteArray(Charsets.UTF_8))
        huid = dashboardHuid
        logger.log("INFO", "PXC_IDENTITY_TX", "0x10011 sent pubkeyLen=${id.publicKeySpkiBase64().length} sigLen=$signature.length verify=$verified")
        logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=0x10010 action=identity-ack replied=true ackCmd=0x10011 id=${frame.identifier} bytes=${reply.toString().toByteArray(Charsets.UTF_8).size}")
        note("INFO", "IDENTITY", "已回复 0x10011 (HUName=$name, verify=$verified)")
    }

    private fun handleCheckSn(output: OutputStream, frame: PxcProtocol.ControlFrame) {
        val obj = PxcProtocol.payloadJson(frame.payload)
        val sn = obj?.optString("sn") ?: ""
        logger.log("INFO", "PXC_SN", "checkSN sn=$sn raw=${PxcProtocol.payloadText(frame.payload).take(300)}")
        // Reply with 0x103e1 empty payload (echo identifier) then 0x201c0 result.
        writeControl(output, PxcProtocol.ackCommand(frame.command), frame.identifier, ByteArray(0))
        val result = JSONObject()
            .put("isOk", true)
            .put("errCode", 0)
            .put("errMsg", "")
            .put("id", sn)
            .put("client_set", "easy_conn")
        synchronized(output) {
            output.write(PxcProtocol.buildControlJson(PxcProtocol.CMD_SN_ACK_LEGACY, frame.identifier, result))
            output.flush()
        }
        logger.log("INFO", "PXC_SN_TX", "0x103e1 + 0x201c0 sent sn=$sn")
        logger.log("INFO", "PXC_CTRL_HANDLED", "cmd=0x103e0 action=sn-ack replied=true ackCmd=0x103e1 id=${frame.identifier} bytes=0 (+0x201c0 result)")
        note("INFO", "SN", "SN 校验已回复 ok")
    }

    private fun serveAux(input: java.io.InputStream, output: OutputStream, port: Int, remote: String) {
        while (running.get()) {
            val frame = PxcProtocol.readAuxiliary(input)
            lastAuxCmd = "0x${frame.command.toString(16)}(token=${frame.token})"
            // v9: aux 114 (60-70 Hz) is sampled to 1-in-300 lines, aux 64 is not logged per
            // frame; both still drive the protocol exactly as before.
            val sample = logSampler.onFrame(frame.command)
            if (sample.log) {
                val sampled = if (sample.count > 0) " sampled=#${sample.count}" else ""
                logger.log("INFO", "PXC_AUX_RX", "tcp$port from=$remote cmd=${frame.command} token=${frame.token} len=${frame.payload.size} hex=${PxcProtocol.hex(frame.payload, 128)}$sampled")
            }
            when (frame.command) {
                PxcProtocol.AUX_CONFIG_CAPTURE -> handleConfigCapture(output, frame)
                PxcProtocol.AUX_GET_VERSION -> writeAux(output, PxcProtocol.AUX_GET_VERSION + 1, frame.token, PxcProtocol.buildVersionAck())
                PxcProtocol.AUX_MEDIA_HEARTBEAT -> writeAux(output, PxcProtocol.AUX_MEDIA_HEARTBEAT + 1, frame.token, ByteArray(0))
                PxcProtocol.AUX_CONFIG_EXTEND -> {
                    val ack = JSONObject().put("state", 0).toString().toByteArray(Charsets.UTF_8)
                    writeAux(output, PxcProtocol.AUX_CONFIG_EXTEND + 1, frame.token, ack)
                }
                PxcProtocol.AUX_DATA_START -> {
                    if (!configured.get()) {
                        logger.log("WARN", "PXC_MEDIA", "dataStart before configCapture")
                        throw IOException("dataStart before configCapture")
                    }
                    writeAux(output, PxcProtocol.AUX_DATA_START + 1, frame.token, ByteArray(0))
                    // Media command 112: the dashboard dropped its stale frames and now waits
                    // for a brand-new IDR (with SPS/PPS) before it serves the TFT again.
                    freshIdrResetRequested.set(true)
                    if (mediaStarted.compareAndSet(false, true)) {
                        mediaReadyAtMs = System.currentTimeMillis()
                        val size = negotiated.get()
                        logger.log("INFO", "PXC_MEDIA_START", "dataStart acked, media ready atMs=$mediaReadyAtMs freshIdrRequested=true")
                        // v11: one line when the waiting session finally reaches the dashboard.
                        logger.log(
                            "INFO", "PXC_DASHBOARD_FOUND",
                            "retry=${dashboardRetries.get()} target=$targetIp size=${size.width}x${size.height}@${size.fps}",
                        )
                        note("INFO", "DASHBOARD", "仪表已连接，进入推流 (retry=${dashboardRetries.get()})")
                        ready.countDown()
                    } else {
                        logger.log("INFO", "PXC_MEDIA_START", "dataStart repeated, fresh IDR gate requested again")
                    }
                }
                PxcProtocol.AUX_DATA_NEXT -> {
                    synchronized(frameLock) {
                        frameRequested.set(true)
                        frameLock.notifyAll()
                    }
                }
                else -> logger.log("INFO", "PXC_AUX_UNKNOWN", "cmd=${frame.command} token=${frame.token} len=${frame.payload.size}")
            }
        }
    }

    private fun handleConfigCapture(output: OutputStream, frame: PxcProtocol.AuxFrame) {
        val config = try {
            PxcProtocol.parseCaptureConfig(frame.payload)
        } catch (e: IOException) {
            logger.log("ERROR", "PXC_CAPTURE_PARSE_FAIL", "${e.message} | payload len=${frame.payload.size}")
            throw e
        }
        if (configured.get()) {
            val cur = negotiated.get()
            if (cur.width != config.width || cur.height != config.height) {
                throw IOException("仪表会话内媒体尺寸变化 ${cur.width}x${cur.height} -> ${config.width}x${config.height}")
            }
        }
        negotiated.set(MediaSize(config.width, config.height, config.fps))
        configured.set(true)
        writeAux(output, PxcProtocol.AUX_CONFIG_CAPTURE + 1, frame.token, PxcProtocol.buildCaptureAck(config))
        logger.log("INFO", "PXC_CAPTURE", "payloadLen=${frame.payload.size} cfg rawFps=${config.reportedFps} fps=${config.fps} encoder=${config.encoder} ext=${config.extensionFlag} -> ack ${config.width}x${config.height}")
        note("INFO", "MEDIA", "媒体配置 ${config.width}x${config.height}@${config.fps}")
        // Some dashboards only start pulling after config ack; ready may also be gated by dataStart.
    }

    /**
     * True once per media command 112: the caller must drop stale frames and serve a
     * brand-new IDR (with SPS/PPS) before it feeds the dashboard again.
     */
    fun consumeFreshIdrResetRequest(): Boolean = freshIdrResetRequested.getAndSet(false)

    /**
     * Dual-channel keepalive: some firmwares (800NK / MTX800) time the session out when the
     * phone stops talking on either CAR_CTRL (10922) or CAR_DATA (10921). We send an empty
     * 0x70000000 control frame on both sockets every second. Failures are logged only.
     */
    private fun keepaliveLoop() {
        val logPolicy = PxcKeepaliveLogPolicy()
        while (running.get()) {
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (!running.get()) break
            val enabled = try {
                context.getSharedPreferences("voge_pxc", Context.MODE_PRIVATE)
                    .getBoolean(KEY_DUAL_HEARTBEAT, true)
            } catch (_: Exception) {
                true
            }
            if (!enabled) continue
            val ctrl = sendKeepalive(controlOutput, controlSocket.get())
            val data = sendKeepalive(dataOutput, dataSocket.get())
            val nowMs = System.currentTimeMillis()
            val decision = logPolicy.onStatus(ctrl, data, nowMs)
            if (decision.shouldLog) {
                val suffix = if (decision.suppressed > 0) " suppressed=${decision.suppressed}" else ""
                logger.log("INFO", "PXC_KEEPALIVE", "ctrl=$ctrl data=$data$suffix")
            }
        }
    }

    private fun sendKeepalive(output: OutputStream?, socket: Socket?): String {
        if (output == null || socket == null || socket.isClosed) return "fail"
        return try {
            writeControl(output, PxcProtocol.CMD_HEARTBEAT, 0, ByteArray(0))
            "ok"
        } catch (e: Exception) {
            logger.log(
                "WARN", "PXC_KEEPALIVE",
                "send failed ${e.javaClass.simpleName}: ${e.message} | ${closeContext()}"
            )
            "fail"
        }
    }

    /** Non-consuming peek: true while an aux 114 frame request waits to be served. */
    fun hasFrameRequest(): Boolean = frameRequested.get()

    fun consumeFrameRequest(timeoutMs: Long): Boolean {        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(frameLock) {
            while (running.get()) {
                if (frameRequested.getAndSet(false)) return true
                val waitMs = deadline - System.currentTimeMillis()
                if (waitMs <= 0) return frameRequested.getAndSet(false)
                try {
                    frameLock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    fun sendAnnexB(accessUnit: ByteArray) {
        val socket = videoSocket.get() ?: throw IOException("PXC video socket not connected")
        if (accessUnit.size < 5) throw IOException("Annex B access unit too small")
        if (!(accessUnit[0] == 0.toByte() && accessUnit[1] == 0.toByte() && accessUnit[2] == 0.toByte() && accessUnit[3] == 1.toByte())) {
            throw IOException("PXC expects Annex B start code")
        }
        val bb = ByteBuffer.allocate(4 + accessUnit.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(accessUnit.size)
        bb.put(accessUnit)
        val bytes = bb.array()
        synchronized(socket) {
            val out = socket.getOutputStream()
            out.write(bytes)
            out.flush()
        }
        val n = framesSent.incrementAndGet()
        lastFrameAt.set(System.currentTimeMillis())
        if (n <= 5 || n % 60 == 0) {
            logger.log("INFO", "PXC_VIDEO_TX", "frame#$n bytes=${accessUnit.size}")
        }
    }

    fun isMediaReady(): Boolean = mediaStarted.get() && videoSocket.get() != null

    /**
     * v11: the dashboard may show up at any time, so one worker keeps resolving,
     * probing and waiting until media starts or the session is stopped.
     *
     * The loop never throws on an absent dashboard: it reports PXC_NO_DASHBOARD once,
     * then PXC_WAIT_DASHBOARD per retry with the 3/5/10/30 s backoff. Every wait goes
     * through [PxcProbePacer], so stopInternal()'s interrupt only ends the loop; a real
     * probe error is logged and retried. Listeners stay owned by [start].
     */
    private fun connectLoop() {
        var target: VogeNetwork.Target? = null
        var retry = 0
        var noDashboardLogged = false
        var noTargetHintLogged = false
        try {
            while (running.get() && !mediaStarted.get()) {
                val attemptStarted = android.os.SystemClock.elapsedRealtime()
                try {
                    // No target: resolve every attempt. With a known target only refresh
                    // via mDNS occasionally (retry % 4), so a stale saved address does not
                    // block the dashboard's reverse connections while discovery stays alive.
                    if (target == null || retry % 4 == 0) {
                        VogeNetwork.resolveTarget(context, manualIp, logger, onLog)?.let { target = it }
                    }
                    if (!running.get() || mediaStarted.get()) break
                    val current = target
                    if (current != null) {
                        targetIp = current.host
                        try {
                            probeOnce(current, retry + 1)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        } catch (e: Exception) {
                            logger.log(
                                "WARN", "PXC_PROBE",
                                "#${retry + 1} ${current.host}:${current.port} ${e.javaClass.simpleName}: ${e.message}"
                            )
                        }
                    } else if (!noTargetHintLogged) {
                        noTargetHintLogged = true
                        val detail = VogeNetwork.noTargetHintDetail()
                        logger.log("WARN", "PXC_NO_TARGET_HINT", detail)
                        onLog("WARN | PXC_NO_TARGET_HINT | $detail")
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (e: Exception) {
                    logger.log(
                        "WARN", "PXC_PROBE",
                        "retry=$retry ${e.javaClass.simpleName}: ${e.message} target=${target?.host ?: "none"}"
                    )
                }
                if (!running.get() || mediaStarted.get()) break
                val targetText = target?.let { "${it.host}:${it.port}" }
                if (!noDashboardLogged) {
                    noDashboardLogged = true
                    logger.log(
                        "WARN", "PXC_NO_DASHBOARD",
                        "首轮未完成媒体协商，进入等待仪表状态 target=${targetText ?: "none"} | ${closeContext()}"
                    )
                    note("WARN", "NO_DASHBOARD", "未找到仪表，转入后台等待；请确认热点与仪表投屏页面")
                }
                val plan = PxcDashboardWait.plan(
                    PxcDashboardWait.nextRetry(retry),
                    targetText,
                    android.os.SystemClock.elapsedRealtime() - attemptStarted,
                )
                retry = plan.retry
                dashboardRetries.set(retry)
                logger.log("INFO", "PXC_WAIT_DASHBOARD", plan.logDetail)
                onLog(plan.message)
                if (!PxcProbePacer.pause(plan.nextMs)) break
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            logger.log("ERROR", "PXC_PROBE_CRASH", "${t.javaClass.simpleName}: ${t.message} target=${target?.host ?: "none"}")
            note("WARN", "PROBE", "探测循环异常结束: ${t.javaClass.simpleName}")
        }
    }

    private fun probeOnce(target: VogeNetwork.Target, attempt: Int) {
        Socket().use { socket ->
            sockets.add(socket)
            try {
                logger.log("INFO", "PXC_PROBE_CONNECT", "#$attempt connecting ${target.host}:${target.port}")
                socket.connect(InetSocketAddress(target.host, target.port), 3000)
                socket.soTimeout = 4000
                val payload = JSONObject().put("phoneType", "Android").put("packageName", context.packageName)
                val packet = PxcProtocol.buildControlJson(PxcProtocol.CMD_PROBE, 0, payload)
                socket.getOutputStream().write(packet)
                socket.getOutputStream().flush()
                logger.log("INFO", "PXC_PROBE_TX", "#$attempt ${target.host}:${target.port} ${payload}")
                val reply = PxcProtocol.readControl(socket.getInputStream())
                val text = PxcProtocol.payloadText(reply.payload)
                val ok = reply.command == PxcProtocol.CMD_PROBE_ACK && PxcProtocol.payloadJson(reply.payload)?.optBoolean("status") == true
                logger.log("INFO", "PXC_PROBE_RX", "#$attempt cmd=0x${reply.command.toUInt().toString(16)} ok=$ok json=${text.take(300)}")
                note(if (ok) "INFO" else "WARN", "PROBE", "探测#$attempt ${if (ok) "OK" else "未确认"} $text")
                if (ok) {
                    VogeNetwork.saveLast(context, target.host, target.port)
                }
            } finally {
                sockets.remove(socket)
            }
        }
    }

    private fun writeControl(output: OutputStream, command: Int, identifier: Int, payload: ByteArray) {
        synchronized(output) {
            output.write(PxcProtocol.buildControl(command, identifier, payload))
            output.flush()
        }
    }

    private fun writeAux(output: OutputStream, command: Int, token: Int, payload: ByteArray) {
        synchronized(output) {
            output.write(PxcProtocol.buildAuxiliary(command, token, payload))
            output.flush()
        }
    }

    private fun note(level: String, event: String, detail: String) {
        logger.log(level, event, detail)
        onLog("$level | $event | $detail")
    }

    /** u32 hex, zero padded, e.g. 0x00010450. */
    private fun hex32(command: Int): String =
        String.format(java.util.Locale.ROOT, "0x%08x", command.toLong() and 0xFFFFFFFFL)

    private fun fail(e: Throwable) {
        if (failure.compareAndSet(null, e)) {
            logger.log("ERROR", "PXC_FAIL", "${e.javaClass.simpleName}: ${e.message} | ${closeContext()}")
            note("ERROR", "FAIL", e.message ?: e.javaClass.simpleName)
            ready.countDown()
        }
    }

    fun checkHealth() {
        failure.get()?.let { throw it }
        if (!running.get()) throw IOException("PXC session closed")
    }

    fun stop() {
        stopInternal(clearActiveOwner = stopOwner)
    }

    private fun stopInternal(clearActiveOwner: (() -> Unit)? = null) {
        if (!running.getAndSet(false)) {
            clearActiveOwner?.let { clearActive(it) }
            return
        }
        ready.countDown()
        synchronized(frameLock) { frameLock.notifyAll() }
        servers.forEach { runCatching { it.close() } }; servers.clear()
        sockets.forEach { runCatching { it.close() } }; sockets.clear()
        val vs = videoSocket.getAndSet(null)
        vs?.let { runCatching { it.close() } }
        pool.shutdownNow()
        try { pool.awaitTermination(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        clearActiveOwner?.let { clearActive(it) }
        logger.log("INFO", "PXC_STOP", "stopped | ${closeContext()}")
    }

    companion object {
        const val KEY_RELAY_PROBE = "pxc_relay_probe_enabled"
        const val KEY_DUAL_HEARTBEAT = "pxc_dual_heartbeat_enabled"
        private val activeStop = AtomicReference<(() -> Unit)?>(null)

        @JvmStatic
        @Synchronized
        fun registerActive(stop: () -> Unit) {
            val prev = activeStop.getAndSet(stop)
            if (prev != null && prev !== stop) {
                try {
                    VogeDiagLoggerHolder.log("INFO", "PXC_SINGLETON", "stopping previous active PXC listener owner before starting new session")
                    prev.invoke()
                } catch (e: Exception) {
                    VogeDiagLoggerHolder.log("WARN", "PXC_SINGLETON", "previous stop failed: ${e.message}")
                }
            }
        }

        @JvmStatic
        fun clearActive(stop: () -> Unit) {
            activeStop.compareAndSet(stop, null)
        }
    }
}

/** Minimal logger bridge for singleton without context; real logs go through instance logger. */
private object VogeDiagLoggerHolder {
    fun log(level: String, event: String, detail: String) {
        try { android.util.Log.i("PXC", "$level $event $detail") } catch (_: Exception) {}
    }
}
