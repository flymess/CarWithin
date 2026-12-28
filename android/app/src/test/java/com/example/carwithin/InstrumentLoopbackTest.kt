package com.example.carwithin

import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.*

class InstrumentLoopbackTest {
    private val local = InetAddress.getByName("127.0.0.1") as Inet4Address

    @Test fun pxcAcceptsOnlySelectedInstrumentAddress() {
        assertTrue(acceptsSelectedInstrument("192.168.50.20", "192.168.50.20"))
        assertFalse(acceptsSelectedInstrument("192.168.50.21", "192.168.50.20"))
        assertFalse(acceptsSelectedInstrument("", "192.168.50.20"))
        assertFalse("blank target must reject reverse connections before resolution",
            acceptsSelectedInstrument("192.168.50.20", ""))
        assertFalse("blank target must reject reverse connections before resolution",
            acceptsSelectedInstrument("192.168.50.20", "   "))
        assertFalse("an empty remote address is never an instrument", acceptsSelectedInstrument("", ""))
    }
    private fun server(port: Int) = ServerSocket(port,1,local).apply { soTimeout=4000 }
    private fun connect(port: Int) = Socket(local,port).apply { soTimeout=4000 }
    private fun Socket.read(size: Int) = TailingProtocol.exact(getInputStream(),size)
    private fun Socket.send(data: ByteArray) = getOutputStream().write(data)

    @Test fun tailingSevenStrictRemoteAndReconnect() {
        val idr = byteArrayOf(0,0,0,1,0x65)
        TailingSeven(local,local).use { connection ->
            connection.start()
            connect(15457).use { assertArrayEquals(byteArrayOf(2,1,0,0,0,0),it.read(6)) }
            connect(17818).use {
                val first = it.read(6)
                assertEquals(238,first[0].toInt() and 255)
                assertEquals(255,it.read(ByteBuffer.wrap(first).getInt(2)+1).last().toInt() and 255)
                assertArrayEquals(byteArrayOf(1,1,0,0,0,0),it.read(6))
            }
            repeat(2) {
                connect(15456).use { video ->
                    val header = ByteBuffer.wrap(video.read(69))
                    assertEquals(1024,header.getShort(65).toInt())
                    assertEquals(600,header.getShort(67).toInt())
                    assertTrue(connection.requestSync())
                    assertFalse(connection.offer(idr,false))
                    assertTrue(connection.offer(idr,true))
                    assertArrayEquals(idr,video.read(idr.size))
                }
            }
        }
        TailingSeven(local,InetAddress.getByName("127.0.0.2")).use { connection ->
            connection.start()
            connect(15456).use { assertEquals(-1,it.getInputStream().read()) }
        }
    }

    // Both PXC sockets carry a full control keepalive every second, even on the auxiliary stream.
    private fun Socket.pxcReply(auxiliary: Boolean): Int {
        val input = java.io.PushbackInputStream(getInputStream(), 4)
        repeat(5) {
            val head = PxcProtocol.readExact(input, 4)
            input.unread(head)
            if (ByteBuffer.wrap(head).order(LITTLE_ENDIAN).int != PxcProtocol.CMD_HEARTBEAT) {
                return if (auxiliary) PxcProtocol.readAuxiliary(input).command else PxcProtocol.readControl(input).command
            }
            val beat = PxcProtocol.readControl(input)
            assertEquals(0, beat.identifier)
            assertTrue(beat.payload.isEmpty())
        }
        error("未收到 PXC 应答")
    }

    @Test fun vogeNullableManualStartupRejectsReverseBeforeTargetAndSavesResolvedPort() {
        val resolverEntered = CountDownLatch(1)
        val resolveGate = CountDownLatch(1)
        val saved = CopyOnWriteArrayList<Pair<String, Int>>()
        val session = PxcSession(
            packageName = "fixture",
            loadIdentity = { error("无需设备身份") },
            logger = PxcLog.get(null),
            manualIp = null,
            onLog = {},
            expectedInstrumentAddress = null,
            resolveTarget = { _, _, _ ->
                resolverEntered.countDown()
                resolveGate.await(3, TimeUnit.SECONDS)
                VogeNetwork.Target("127.0.0.1", 10930, "test")
            },
            saveTarget = { host, port -> saved.add(host to port) },
        )
        try {
            server(10930).use { probe ->
                session.start("127.0.0.1")
                assertTrue("target resolver did not start", resolverEntered.await(3, TimeUnit.SECONDS))
                connect(10922).use { control ->
                    assertEquals("reverse connection must be closed before target resolution",
                        -1, control.getInputStream().read())
                }
                assertFalse(session.isMediaReady())
                assertEquals("target must still be blank before resolution", "", session.lastTarget())
                resolveGate.countDown()
                probe.accept().use { socket ->
                    socket.soTimeout = 3000
                    assertEquals(0x70000010, PxcProtocol.readControl(socket.getInputStream()).command)
                    socket.send(PxcProtocol.buildControl(0x70000011, 0, """{"status":true}""".toByteArray()))
                }
                val deadline = System.currentTimeMillis() + 3000
                while (saved.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertEquals(listOf("127.0.0.1" to 10930), saved)
                assertEquals("127.0.0.1", session.lastTarget())
                connect(10922).use { control ->
                    control.send(PxcProtocol.buildControl(0x10000))
                    assertEquals(0x10001, control.pxcReply(auxiliary = false))
                }
            }
        } finally {
            resolveGate.countDown()
            session.stop()
        }
    }

    @Test fun pxcRejectsIntruderBeforeTargetResolvedThenInstrumentConnects() {
        val otherDeviceIp = otherDeviceAddress()
        val resolverEntered = CountDownLatch(1)
        val resolveGate = CountDownLatch(1)
        val saved = CopyOnWriteArrayList<Pair<String, Int>>()
        val data = byteArrayOf(0,0,0,1,0x65,0,0,0)
        val session = PxcSession(
            packageName = "fixture",
            loadIdentity = { error("无需设备身份") },
            logger = PxcLog.get(null),
            manualIp = null,
            onLog = {},
            expectedInstrumentAddress = null,
            resolveTarget = { _, _, _ ->
                resolverEntered.countDown()
                resolveGate.await(3, TimeUnit.SECONDS)
                VogeNetwork.Target("127.0.0.1", 10930, "test")
            },
            saveTarget = { host, port -> saved.add(host to port) },
        )
        try {
            server(10930).use { probe ->
                session.start("127.0.0.1")
                assertTrue("target resolver did not start", resolverEntered.await(3, TimeUnit.SECONDS))
                assertEquals("target must be unresolved", "", session.lastTarget())

                // Race window: target not resolved yet, so another device reverse-connecting to
                // 10920 from a second local IPv4 must be closed and never become the video link.
                Socket(local, 10920, otherDeviceIp, 0).use { intruder ->
                    intruder.soTimeout = 3000
                    assertEquals(-1, intruder.getInputStream().read())
                }
                assertFalse(session.isMediaReady())

                resolveGate.countDown()
                probe.accept().use { socket ->
                    socket.soTimeout = 3000
                    assertEquals(0x70000010, PxcProtocol.readControl(socket.getInputStream()).command)
                    socket.send(PxcProtocol.buildControl(0x70000011, 0, """{"status":true}""".toByteArray()))
                }
                val deadline = System.currentTimeMillis() + 3000
                while (saved.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertEquals(listOf("127.0.0.1" to 10930), saved)
                assertEquals("127.0.0.1", session.lastTarget())

                // Once the target is resolved, only that address is accepted.
                Socket(local, 10920, otherDeviceIp, 0).use { intruder ->
                    intruder.soTimeout = 3000
                    assertEquals(-1, intruder.getInputStream().read())
                }

                // The resolved dashboard reverse-connects from 127.0.0.1 and the media link works.
                connect(10922).use { control ->
                    control.send(PxcProtocol.buildControl(0x10000))
                    assertEquals(0x10001, control.pxcReply(auxiliary = false))
                    connect(10921).use { media ->
                        val config = ByteBuffer.allocate(16).order(LITTLE_ENDIAN).putShort(800).putShort(480).putInt(30).array()
                        media.send(PxcProtocol.buildAuxiliary(16, 0, config))
                        assertEquals(17, media.pxcReply(auxiliary = true))
                        connect(10920).use { video ->
                            media.send(PxcProtocol.buildAuxiliary(112))
                            assertEquals(113, media.pxcReply(auxiliary = true))
                            media.send(PxcProtocol.buildAuxiliary(114))
                            assertTrue(session.consumeFrameRequest(1500))
                            assertTrue(session.isMediaReady())
                            assertTrue(session.consumeFreshIdrResetRequest())
                            assertEquals(800, session.negotiatedSize().width)
                            session.sendAnnexB(data)
                            assertEquals(data.size, ByteBuffer.wrap(video.read(4)).order(LITTLE_ENDIAN).int)
                            assertArrayEquals(data, video.read(data.size))
                        }
                    }
                }
            }
        } finally {
            resolveGate.countDown()
            session.stop()
        }
    }

    @Test fun vogeListenerBindsSelectedLocalAddressAndProbeUsesIt() {
        val session = PxcSession(
            packageName = "fixture",
            loadIdentity = { error("无需设备身份") },
            logger = PxcLog.get(null),
            manualIp = null,
            onLog = {},
            expectedInstrumentAddress = null,
            resolveTarget = { _, _, _ -> VogeNetwork.Target("127.0.0.1", 10930, "test") },
        )
        try {
            server(10930).use { probe ->
                // Listener and probe both bind the selected local address instead of 0.0.0.0.
                session.start("127.0.0.1")
                probe.accept().use { socket ->
                    socket.soTimeout = 3000
                    assertEquals("127.0.0.1", socket.inetAddress.hostAddress)
                    assertEquals(0x70000010, PxcProtocol.readControl(socket.getInputStream()).command)
                    socket.send(PxcProtocol.buildControl(0x70000011, 0, """{"status":true}""".toByteArray()))
                }
                connect(10922).use { control ->
                    control.send(PxcProtocol.buildControl(0x10000))
                    assertEquals(0x10001, control.pxcReply(auxiliary = false))
                }
            }
        } finally { session.stop() }
    }

    @Test fun vogeAcceptsOnlyConfiguredMediaAndHandlesNewIdr() {
        val session = PxcSession("fixture",{ error("无需设备身份") },PxcLog.get(null),"127.0.0.1",{})
        val data = byteArrayOf(0,0,0,1,0x65,0,0,0)
        try {
            server(10930).use { wake ->
                session.start("127.0.0.1")
                wake.accept().use {
                    it.soTimeout = 3000
                    assertEquals(0x70000010,PxcProtocol.readControl(it.getInputStream()).command)
                    it.send(PxcProtocol.buildControl(0x70000011,0,"""{"status":true}""".toByteArray()))
                }
                connect(10922).use { control ->
                    control.send(PxcProtocol.buildControl(0x10000))
                    assertEquals(0x10001, control.pxcReply(auxiliary = false))
                    connect(10921).use { media ->
                        val config = ByteBuffer.allocate(16).order(LITTLE_ENDIAN).putShort(800).putShort(480).putInt(30).array()
                        media.send(PxcProtocol.buildAuxiliary(16,0,config))
                        assertEquals(17, media.pxcReply(auxiliary = true))
                        connect(10920).use { video ->
                            // The pure address predicate test above covers the rejected-device
                            // branch. Keep this live connection open to prove an accepted video
                            // socket remains usable after that decision.
                            repeat(2) {
                                media.send(PxcProtocol.buildAuxiliary(112))
                                assertEquals(113, media.pxcReply(auxiliary = true))
                                media.send(PxcProtocol.buildAuxiliary(114))
                                assertTrue(session.consumeFrameRequest(1500))
                                assertTrue(session.isMediaReady())
                                assertTrue(session.consumeFreshIdrResetRequest())
                                assertEquals(800,session.negotiatedSize().width)
                                session.sendAnnexB(data)
                                assertEquals(8,ByteBuffer.wrap(video.read(4)).order(LITTLE_ENDIAN).int)
                                assertArrayEquals(data,video.read(8))
                            }
                        }
                    }
                }
            }
        } finally { session.stop() }
    }

    @Test fun pxcOtherDeviceCannotReplaceVideo() {
        val otherDeviceIp = otherDeviceAddress()
        val data = byteArrayOf(0,0,0,1,0x65,0,0,0)
        val session = PxcSession("fixture",{ error("无需设备身份") },PxcLog.get(null),"127.0.0.1",{},
            expectedInstrumentAddress = "127.0.0.1")
        try {
            server(10930).use { wake ->
                session.start("127.0.0.1")
                wake.accept().use {
                    it.soTimeout = 3000
                    assertEquals(0x70000010,PxcProtocol.readControl(it.getInputStream()).command)
                    it.send(PxcProtocol.buildControl(0x70000011,0,"""{"status":true}""".toByteArray()))
                }
                connect(10922).use { control ->
                    control.send(PxcProtocol.buildControl(0x10000))
                    assertEquals(0x10001, control.pxcReply(auxiliary = false))
                    connect(10921).use { media ->
                        val config = ByteBuffer.allocate(16).order(LITTLE_ENDIAN).putShort(800).putShort(480).putInt(30).array()
                        media.send(PxcProtocol.buildAuxiliary(16,0,config))
                        assertEquals(17, media.pxcReply(auxiliary = true))
                        connect(10920).use { video ->
                            media.send(PxcProtocol.buildAuxiliary(112))
                            assertEquals(113, media.pxcReply(auxiliary = true))
                            assertTrue(session.isMediaReady())

                            // A different device reverse-connects to 10920 from a second local IPv4.
                            // acceptLoop validates the remote address before videoSocket.getAndSet,
                            // so this socket must be closed without replacing the active video link.
                            Socket(local, 10920, otherDeviceIp, 0).use { intruder ->
                                intruder.soTimeout = 3000
                                assertEquals(-1, intruder.getInputStream().read())
                            }
                            assertTrue(session.isMediaReady())
                            session.sendAnnexB(data)
                            assertEquals(data.size,ByteBuffer.wrap(video.read(4)).order(LITTLE_ENDIAN).int)
                            assertArrayEquals(data,video.read(data.size))
                        }
                    }
                }
            }
        } finally { session.stop() }
    }

    private fun otherDeviceAddress(): Inet4Address {
        val candidates = NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .toList()
        val failures = mutableListOf<String>()
        for (candidate in candidates) {
            val probe = probeSourceAddress(candidate)
            if (probe == candidate.hostAddress) return candidate
            failures.add("${candidate.hostAddress}: $probe")
        }
        Assume.assumeTrue("no usable secondary local IPv4 for other-device reverse connection; " +
            "candidates=${candidates.map { it.hostAddress }}, probes=[${failures.joinToString("; ")}]",
            false)
        throw AssertionError("Assume failed")
    }

    /** Returns the peer IP seen by a loopback server when connecting bound to [source], or a failure reason. */
    private fun probeSourceAddress(source: Inet4Address): String {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, local).use { probeServer ->
                probeServer.soTimeout = 1000
                val accepted = executor.submit(Callable {
                    try {
                        probeServer.accept().use { it.inetAddress.hostAddress }
                    } catch (e: SocketTimeoutException) {
                        "accept timed out"
                    } catch (e: IOException) {
                        "accept failed: ${e.message}"
                    }
                })
                try {
                    Socket().use { socket ->
                        socket.soTimeout = 1000
                        socket.bind(InetSocketAddress(source, 0))
                        socket.connect(InetSocketAddress(local, probeServer.localPort), 1000)
                    }
                } catch (e: IOException) {
                    accepted.cancel(true)
                    return "connect failed: ${e.message}"
                }
                return try {
                    accepted.get(1, TimeUnit.SECONDS)
                } catch (e: TimeoutException) {
                    accepted.cancel(true)
                    "accept timed out"
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun verifyHeartbeatRequiresRightCounterAndMode() {
        val peer = InetAddress.getByName("127.0.0.2") as Inet4Address
        val route = P2pController.Route(null,"lo",local,peer,null)
        val worker = Executors.newSingleThreadExecutor()
        try {
            DatagramSocket(5013,peer).use { remote ->
                remote.soTimeout = 3000
                for (model in listOf(InstrumentModel.NINEBOT_FIVE, InstrumentModel.NINEBOT_SEVEN, InstrumentModel.NINEBOT_JPEG)) {
                    for (invalid in listOf(true,false)) {
                        val result = worker.submit<Boolean> { verifyInstrument(model,route,"test") }
                        val p = DatagramPacket(ByteArray(128),128)
                        remote.receive(p)
                        val answer = p.data.copyOf(if (model==InstrumentModel.NINEBOT_SEVEN) 24 else 20)
                        answer[3] = (answer.size/4-1).toByte()
                        answer[7] = 1
                        answer.fill(0,8,12)
                        answer[16] = 2
                        if (invalid) answer[12]++
                        remote.send(DatagramPacket(answer,answer.size,p.socketAddress))
                        assertEquals(model.name,!invalid,result.get(2,TimeUnit.SECONDS))
                    }
                }
            }
        } finally { worker.shutdownNow() }
    }
    @Test fun declaredJpegNegotiatesAndSendsTemplate() {
        val rules = """{"version":1,"start":[{"sendHex":"A3 10","reply":{"bytes":7,"prefixHex":"A3 11"}}],
            "displayReply":{"step":0,"widthOffset":2,"heightOffset":4,"fpsOffset":6,"bigEndian":true},
            "output":{"width":960,"height":480,"fps":10},"chunkBytes":1024,"frameLimit":65536,
            "packetHeader":["hex:CA FE","u32be:frame","u32le:offset","u16be:chunkBytes","u8:sum8"]}"""
        val preset = readVehicleProfiles("""{"schemaVersion":1,"id":"example.jpeg","revision":1,
            "name":"模拟仪表","address":"192.168.50.20","engine":"declared-jpeg-v1","controlPort":19090,
            "videoPort":19091,"protocolRules":$rules}""").single()
        val worker = Executors.newSingleThreadExecutor()
        try {
            server(19090).use { server ->
                java.net.DatagramSocket(19091,local).use { socket ->
                    socket.soTimeout = 4000
                    val sender = worker.submit {
                        DeclaredOutput(preset,P2pController.Route(null,"lo",local,local,null)).use { output ->
                            assertArrayEquals(intArrayOf(800,480,20),output.start())
                            output.send(byteArrayOf(1,2,3),false,0)
                        }
                    }
                    server.accept().use { tcp ->
                        tcp.soTimeout = 4000
                        assertArrayEquals("A310".hexPacket(),tcp.read(2))
                        tcp.send("A311032001E014".hexPacket())
                        sender.get(4,TimeUnit.SECONDS)
                        val packet = java.net.DatagramPacket(ByteArray(100),100)
                        socket.receive(packet)
                        assertArrayEquals("CA FE 00000000 00000000 0003 06 010203".hexPacket(),packet.data.copyOf(packet.length))
                    }
                }
            }
        } finally { worker.shutdownNow() }
    }
}
