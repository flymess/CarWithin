package com.example.carwithin

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the VOGE 250RR EasyConn/PXC startup path.
 *
 * VOGE_PXC starts independently of a pre-existing P2P route: ProjectionService passes a
 * null route to InstrumentOutput, MirrorSession creates PxcServer and runs target
 * resolution while all non-PXC transports keep their route requirements.
 */
class VogeRouteContractTest {
    private fun mainSource(name: String): String {
        val candidates = listOf(
            File("src/main/java/com/example/carwithin/$name"),
            File("android/app/src/main/java/com/example/carwithin/$name"),
        )
        return candidates.first { it.isFile }.readText()
    }

    private fun projectionServiceSource(): String = mainSource("ProjectionService.kt")

    private fun functionBody(source: String, name: String): String {
        val declaration = source.indexOf("fun $name(")
        require(declaration >= 0) { "missing function $name" }
        val open = source.indexOf(123.toChar(), declaration)
        require(open >= 0) { "missing body for $name" }
        var depth = 0
        var index = open
        while (index < source.length) {
            val c = source[index]
            if (c == 123.toChar()) depth++
            if (c == 125.toChar()) {
                depth--
                if (depth == 0) return source.substring(open, index + 1)
            }
            index++
        }
        error("unterminated body for $name")
    }

    @Test
    fun vogePxcStartsWithoutRouteWhileOtherTransportsRemainGuarded() {
        val source = projectionServiceSource()
        val startCarLife = functionBody(source, "startCarLife")
        assertTrue(startCarLife.contains("connectCarLifeSource(host, retryStarterRestart)"))
        assertTrue(startCarLife.contains("if (autoOutput) beginInstrument(canReconnect)"))
        assertFalse("Use Transport.VOGE_PXC, not the old Transport.PXC name", source.contains("Transport.PXC"))

        val prepareInstrument = functionBody(source, "prepareInstrument")
        assertTrue(prepareInstrument.contains("StreamProfile.Transport.VOGE_PXC"))
        assertTrue(prepareInstrument.contains("startOutput(false)"))

        val startOutput = functionBody(source, "startOutput")
        assertTrue(startOutput.contains("StreamProfile.Transport.VOGE_PXC"))
        assertFalse("PXC must use the shared startup path", startOutput.contains("Transport.PXC"))
        val targetLine = startOutput.indexOf("val target = if (vogePxc) null else route ?: return")
        assertTrue("non-PXC transports must still require a route", targetLine >= 0)
        val routeGuard = startOutput.indexOf("route ?: return")
        val outputIndex = startOutput.indexOf("InstrumentOutput(")
        assertTrue("InstrumentOutput must start after route handling", outputIndex > routeGuard)
        assertTrue(startOutput.substring(outputIndex).contains("this, target, profile"))
        assertTrue("a known P2P route still carries the selected instrument address into PXC",
            startOutput.contains("selectedInstrumentAddress = if (vogePxc) route?.remote()?.hostAddress else null") &&
                startOutput.contains("selectedInstrumentAddress = selectedInstrumentAddress"))
    }

    @Test
    fun vogePxcServerIsRouteIndependentAndSocketStillRequiresRoute() {
        val mirror = mainSource("MirrorSession.java")
        val vogeStart = mirror.indexOf("PxcServer voge =")
        assertTrue("VOGE PXC server declaration missing", vogeStart >= 0)
        val vogeEnd = mirror.indexOf("vogeServer=voge", vogeStart)
        assertTrue("VOGE PXC server assignment missing", vogeEnd > vogeStart)
        val vogeStatement = mirror.substring(vogeStart, vogeEnd)
        assertTrue(
            "VOGE_PXC must create PxcServer independently of a route",
            vogeStatement.contains("StreamProfile.Transport.VOGE_PXC") &&
                vogeStatement.contains("new PxcServer(")
        )
        assertTrue("PXC receives the route's selected instrument address explicitly",
            vogeStatement.contains("vogeSelectedAddress"))
        assertTrue(mirror.contains("route.remote().getHostAddress()"))
        assertFalse(
            "VOGE PXC server must not require a route",
            vogeStatement.contains("route!=null") || vogeStatement.contains("route != null")
        )
        assertTrue(mirror.contains("if(route==null) throw new IllegalStateException(\"P2P route required\")"))
        assertTrue(mirror.contains("boolean self=route==null && voge==null;"))
        assertTrue(mirror.contains("VogeNetwork.localIpv4(context)"))
        assertTrue(mirror.contains("PxcCanvasPolicy.canvasFor("))
        assertTrue(mirror.contains("PxcCanvasPolicy.bitrateFor("))

        val server = mainSource("PxcServer.kt")
        assertTrue(server.contains("manualIp: String?"))
        assertFalse("PxcServer must allow a null manual target", server.contains("requireNotNull(manualIp)"))
        assertTrue(server.contains("VogeNetwork.resolveTarget"))
        assertTrue(server.contains("VogeNetwork.saveLast"))
        assertTrue(server.contains("expectedInstrumentAddress"))

        val output = mainSource("InstrumentOutput.kt")
        assertTrue(output.contains("route: P2pController.Route?"))
        assertTrue(output.contains("selectedInstrumentAddress: String? = null"))
    }

    @Test
    fun vogePxcConnectionLifecycleSurvivesPauseAndStopsOnDisconnect() {
        val source = projectionServiceSource()
        val startOutput = functionBody(source, "startOutput")
        assertTrue("route-less PXC startup must report connecting instead of claiming a connection",
            startOutput.contains("connecting = if (vogePxc && !it.connected) true else it.connecting"))
        assertTrue(startOutput.contains("connection = if (vogePxc && !it.connected)"))
        assertTrue("connected is set only after the dashboard reports media ready",
            startOutput.contains("if (vogePxc && status.startsWith(\"仪表已连接\"))") &&
                startOutput.contains("connected = true"))
        assertFalse("startup must not force connected before a dashboard connects",
            startOutput.contains("connected = if (vogePxc) true else it.connected"))

        val stopOutput = functionBody(source, "stopOutput")
        assertTrue(stopOutput.contains("StreamProfile.Transport.VOGE_PXC"))
        assertTrue("Paused connected PXC output must keep resume controls reachable",
            stopOutput.contains("if (current.connected) \"PXC 就绪 ·"))
        assertTrue(stopOutput.contains("connecting = if (vogePxc) false else current.connecting"))
        assertFalse("stopOutput must not force connected before a dashboard connects",
            stopOutput.contains("connected = if (vogePxc) true else it.connected"))

        val disconnect = functionBody(source, "disconnect")
        val voge = disconnect.indexOf("StreamProfile.Transport.VOGE_PXC")
        assertTrue("disconnect must handle the route-less PXC lifecycle", voge >= 0)
        val end = disconnect.indexOf("if (!apRoute)", voge)
        assertTrue(end > voge)
        val branch = disconnect.substring(voge, end)
        assertTrue("disconnect must stop the route-less PXC session", branch.contains("stopOutput()"))
        assertTrue(branch.contains("connected = false"))
        assertTrue(branch.contains("\"仪表未连接\""))
    }
}
