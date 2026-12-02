/*
 * CarWithin - Voge 250RR PXC support
 * Protocol facts from App/EasyConnDiscovery.swift (GPL-3.0, same repository).
 */
package com.example.carwithin

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object VogeNetwork {
    data class Target(val host: String, val port: Int, val source: String, val serviceName: String = "", val packageName: String = "")

    private const val PREFS = "voge_pxc"
    private const val K_HOST = "last_host"
    private const val K_PORT = "last_port"

    @JvmStatic
    fun localIpv4(context: Context): String? {
        // Prefer active network that looks like hotspot/wifi and has a private address.
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.activeNetwork?.let { net ->
                cm.getLinkProperties(net)?.linkAddresses?.forEach { la ->
                    val a = la.address
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val ip = a.hostAddress ?: return@forEach
                        if (isPrivateIpv4(ip)) return ip
                    }
                }
            }
        } catch (_: Exception) {}
        // Fallback: scan interfaces, prefer hotspot/wlan/ap/swlan private IPv4.
        var fallback: String? = null
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase(Locale.ROOT)
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") || name.startsWith("v4-rmnet")) continue
                for (addr in iface.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivateIpv4(ip)) continue
                    if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap")) {
                        return ip
                    }
                    if (fallback == null) fallback = ip
                }
            }
        } catch (_: Exception) {}
        // Last resort: any private IPv4 from active network (already tried) or any private from scan.
        if (fallback != null) return fallback
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.activeNetwork?.let { net ->
                cm.getLinkProperties(net)?.linkAddresses?.forEach { la ->
                    val a = la.address
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) return a.hostAddress
                }
            }
        } catch (_: Exception) {}
        return null
    }

    @JvmStatic
    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    @JvmStatic
    fun sameSubnet24(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val pa = a.split('.')
        val pb = b.split('.')
        if (pa.size != 4 || pb.size != 4) return false
        return pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2]
    }

    @JvmStatic
    fun gatewayFrom(localIp: String?): String? {
        if (localIp.isNullOrBlank()) return null
        val parts = localIp.split('.')
        if (parts.size != 4) return null
        return "${parts[0]}.${parts[1]}.${parts[2]}.1"
    }

    /** v12: pure decision - gateway fallback is only allowed when there is prior evidence. */
    @JvmStatic
    fun shouldFallbackGateway(hasSavedAddress: Boolean, hasManualIp: Boolean): Boolean =
        hasSavedAddress || hasManualIp

    /** v12: pure decision - build NO_TARGET_HINT detail text. */
    @JvmStatic
    fun noTargetHintDetail(): String =
        "未发现仪表，请先让仪表连上手机热点并在仪表上打开手机互联/投屏页；" +
            "或到「设置→诊断与实验→无极 250RR」手动填写仪表 IP"

    @JvmStatic
    fun saveLast(context: Context, host: String, port: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_HOST, host).putInt(K_PORT, port).apply()
    }

    @JvmStatic
    fun loadLast(context: Context): Target? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val host = p.getString(K_HOST, null)?.trim().orEmpty()
        val port = p.getInt(K_PORT, PxcProtocol.PORT_PROBE)
        if (host.isBlank()) return null
        return Target(host, port, "saved")
    }

    /**
     * v12: resolve probe target. Manual IP is always highest priority.
     * Order: manual -> mDNS -> last-success address -> same-subnet gateway
     * (gateway only when there is a previous success record or manual IP).
     * If nothing is usable, emit PXC_NO_TARGET_HINT and return null so the
     * caller keeps waiting/retrying mDNS without ECONNREFUSED-spamming a router.
     */
    @JvmStatic
    fun resolveTarget(context: Context, manualIp: String?, logger: VogeDiagLogger, onLog: (String) -> Unit): Target? {
        val manual = manualIp?.trim().orEmpty()
        if (manual.isNotBlank()) {
            logger.log("INFO", "TARGET", "manual ip=$manual")
            onLog("INFO | TARGET | 使用手动 IP $manual")
            return Target(manual, PxcProtocol.PORT_PROBE, "manual")
        }
        val mdns = discoverMdns(context, logger, onLog, timeoutMs = 6000)
        if (mdns != null) return mdns
        val saved = loadLast(context)
        if (saved != null) {
            logger.log("INFO", "TARGET", "mDNS miss, using saved ${saved.host}:${saved.port}")
            onLog("INFO | TARGET | 未发现 mDNS，使用上次仪表 ${saved.host}:${saved.port}")
            return saved
        }
        val localIp = localIpv4(context)
        val gw = gatewayFrom(localIp)
        if (shouldFallbackGateway(hasSavedAddress = false, hasManualIp = manual.isNotBlank()) &&
            !gw.isNullOrBlank() && sameSubnet24(localIp, gw)
        ) {
            logger.log("INFO", "TARGET", "fallback gateway $gw:${PxcProtocol.PORT_PROBE} (local=$localIp)")
            onLog("INFO | TARGET | 回退同网段网关 ${gw}:${PxcProtocol.PORT_PROBE}")
            return Target(gw, PxcProtocol.PORT_PROBE, "gateway")
        }
        // v12: no mDNS, no saved, no manual IP - do not blindly probe gateway.
        logger.log("INFO", "TARGET", "no mdns/saved/manual target (local=$localIp gw=$gw)")
        return null
    }

    /** Discover _EasyConn._tcp. via NsdManager. Returns first resolved IPv4 endpoint. */
    @JvmStatic
    fun discoverMdns(context: Context, logger: VogeDiagLogger, onLog: (String) -> Unit, timeoutMs: Long = 6000): Target? {
        val nsd = try { context.getSystemService(NsdManager::class.java) } catch (_: Exception) { null }
            ?: return null
        val result = AtomicReference<Target?>(null)
        val done = CountDownLatch(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                logger.log("INFO", "MDNS", "discovery started $serviceType timeoutMs=$timeoutMs")
                onLog("INFO | MDNS | 搜索 _EasyConn._tcp. (${timeoutMs}ms)")
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                logger.log("WARN", "MDNS", "start failed code=$errorCode")
                onLog("WARN | MDNS | 启动发现失败 code=$errorCode")
                done.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                logger.log("WARN", "MDNS", "stop failed code=$errorCode")
            }
            override fun onDiscoveryStopped(serviceType: String) {
                logger.log("INFO", "MDNS", "discovery stopped")
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                logger.log("INFO", "MDNS", "found name=${serviceInfo.serviceName} type=${serviceInfo.serviceType}")
                resolveService(nsd, serviceInfo, logger, onLog, result, done)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                logger.log("INFO", "MDNS", "lost ${serviceInfo.serviceName}")
            }
        }
        try {
            nsd.discoverServices("_EasyConn._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            logger.log("WARN", "MDNS", "discoverServices exception: ${e.message}")
            onLog("WARN | MDNS | discoverServices 异常: ${e.message}")
            return null
        }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        val found = result.get()
        if (found == null) {
            logger.log("WARN", "MDNS", "未在 ${timeoutMs}ms 内解析到 _EasyConn._tcp. 服务")
            onLog("WARN | MDNS | ${timeoutMs}ms 内未发现仪表 mDNS 服务")
        }
        return found
    }

    private fun resolveService(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        logger: VogeDiagLogger,
        onLog: (String) -> Unit,
        result: AtomicReference<Target?>,
        done: CountDownLatch,
    ) {
        val resolver = object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                logger.log("WARN", "MDNS", "resolve failed ${si.serviceName} code=$errorCode")
            }
            override fun onServiceResolved(si: NsdServiceInfo) {
                val host = si.host?.hostAddress?.trim().orEmpty()
                val port = si.port
                val attrs = si.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
                val pkg = decodeHexAscii(attrs["packagename"]) ?: attrs["packagename"].orEmpty()
                logger.log("INFO", "MDNS", "resolved name=${si.serviceName} host=$host port=$port attrs=$attrs pkg=$pkg")
                onLog("INFO | MDNS | ${si.serviceName} $host:$port pkg=$pkg")
                if (host.isNotBlank() && !host.startsWith("127.") && port in 1..65535 && result.compareAndSet(null, Target(host, port, "mdns", si.serviceName, pkg))) {
                    done.countDown()
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(serviceInfo, resolver)
        } catch (e: Exception) {
            logger.log("WARN", "MDNS", "resolve exception: ${e.message}")
        }
    }

    /** TXT values in EasyConn are sometimes ASCII hex of a decimal string. */
    private fun decodeHexAscii(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val clean = value.trim()
        if (clean.length % 2 != 0) return clean
        val bytes = try {
            ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            return clean
        }
        val ascii = bytes.toString(Charsets.UTF_8)
        return if (ascii.all { it.isDigit() || it == '.' || it == '-' || it == '_' }) ascii else clean
    }
}
