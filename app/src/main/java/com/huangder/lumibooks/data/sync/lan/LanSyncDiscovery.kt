package com.huangder.lumibooks.data.sync.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local network service advertising & discovery using Android NsdManager (mDNS)
 * plus direct local IPv4 interface enumeration for manual IP:port fallback.
 */
@Singleton
class LanSyncDiscovery @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val nsdManager: NsdManager? by lazy {
        runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    }
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val _peers = MutableStateFlow<List<LanPeer>>(emptyList())
    val peers: StateFlow<List<LanPeer>> = _peers.asStateFlow()

    private val peerMap = ConcurrentHashMap<String, LanPeer>()
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val serviceInfoCallbacks = ConcurrentHashMap<String, Any>()
    @Volatile private var ownServerId: String? = null
    @Volatile private var ownServiceName: String? = null

    /** Returns a SocketFactory bound directly to Wi-Fi so active VPNs (tun0) do not hijack LAN transfers. */
    fun wifiSocketFactory(): javax.net.SocketFactory? = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        @Suppress("DEPRECATION")
        cm.allNetworks.firstOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }?.socketFactory
    }.getOrNull()

    fun localIpv4Addresses(): List<String> = runCatching {
        val candidates = linkedMapOf<String, String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val name = iface.name.orEmpty().lowercase()
            if (isExcludedInterfaceName(name)) continue
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    addr.hostAddress?.takeIf { it.isNotBlank() }?.let { ip ->
                        candidates.putIfAbsent(ip, name)
                    }
                }
            }
        }
        candidates.entries.sortedWith(
            compareByDescending<Map.Entry<String, String>> { isPreferredLanInterface(it.value) }
                .thenByDescending { it.key.startsWith("192.168.") }
                .thenByDescending { it.key.startsWith("10.") }
                .thenBy { it.key }
        ).map { it.key }
    }.getOrDefault(emptyList())

    private fun isExcludedInterfaceName(name: String): Boolean =
        name.startsWith("tun") ||
            name.startsWith("tap") ||
            name.startsWith("ppp") ||
            name.startsWith("rmnet") ||
            name.startsWith("ccmni") ||
            name.startsWith("pdp") ||
            name.startsWith("dummy") ||
            name.startsWith("v4-") ||
            name.startsWith("wg")

    private fun isPreferredLanInterface(name: String): Boolean =
        name.startsWith("wlan") ||
            name.startsWith("swlan") ||
            name.startsWith("ap") ||
            name.startsWith("eth")

    fun registerService(port: Int, deviceName: String, serverId: String) {
        unregisterService()
        val manager = nsdManager ?: return
        ownServerId = serverId
        val safeName = deviceName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(24).ifBlank { "LumiBooks" }
        val info = NsdServiceInfo().apply {
            serviceName = "LumiBooks-$safeName-${serverId.take(4)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute(ATTR_VER, LanCatalog.PROTOCOL_VERSION.toString())
            setAttribute(ATTR_DEVICE, deviceName.take(40))
            setAttribute(ATTR_SERVER_ID, serverId)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                ownServiceName = serviceInfo.serviceName
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: code=$errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                ownServiceName = null
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: code=$errorCode")
            }
        }
        registrationListener = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Log.w(TAG, "registerService error: ${it.message}") }
    }

    fun unregisterService() {
        val manager = nsdManager
        val listener = registrationListener
        registrationListener = null
        ownServerId = null
        ownServiceName = null
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
    }

    fun startDiscovery() {
        stopDiscovery()
        val manager = nsdManager ?: return
        peerMap.clear()
        _peers.value = emptyList()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == ownServiceName) return
                resolvePeer(manager, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                unregisterServiceInfoCallback(manager, serviceInfo.serviceName)
                if (peerMap.remove(serviceInfo.serviceName) != null) {
                    emitPeers()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD startDiscovery failed: code=$errorCode")
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stopDiscovery failed: code=$errorCode")
            }
        }
        discoveryListener = listener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Log.w(TAG, "discoverServices error: ${it.message}") }
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null) {
            if (listener != null) {
                runCatching { manager.stopServiceDiscovery(listener) }
            }
            for (name in serviceInfoCallbacks.keys.toList()) {
                unregisterServiceInfoCallback(manager, name)
            }
        }
        serviceInfoCallbacks.clear()
    }

    private fun resolvePeer(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit

                override fun onServiceUpdated(resolved: NsdServiceInfo) {
                    recordResolvedService(resolved)
                }

                override fun onServiceLost() {
                    if (peerMap.remove(serviceInfo.serviceName) != null) emitPeers()
                }

                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            serviceInfoCallbacks[serviceInfo.serviceName] = callback
            runCatching { manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback) }
        } else {
            @Suppress("DEPRECATION")
            val resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed for ${info.serviceName}: code=$errorCode")
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    recordResolvedService(resolved)
                }
            }
            @Suppress("DEPRECATION")
            runCatching { manager.resolveService(serviceInfo, resolveListener) }
        }
    }

    private fun unregisterServiceInfoCallback(manager: NsdManager, serviceName: String) {
        val cb = serviceInfoCallbacks.remove(serviceName) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            cb is NsdManager.ServiceInfoCallback
        ) {
            runCatching { manager.unregisterServiceInfoCallback(cb) }
        }
    }

    private fun recordResolvedService(resolved: NsdServiceInfo) {
        val serverId = resolved.attributes[ATTR_SERVER_ID]?.toString(Charsets.UTF_8).orEmpty()
        if (serverId.isNotBlank() && serverId == ownServerId) return
        val deviceName = resolved.attributes[ATTR_DEVICE]?.toString(Charsets.UTF_8)
            ?.takeIf { it.isNotBlank() } ?: resolved.serviceName
        val host = extractPreferredHost(resolved) ?: return
        val port = resolved.port
        if (port !in 1..65535) return
        peerMap[resolved.serviceName] = LanPeer(
            serviceName = resolved.serviceName,
            deviceName = deviceName,
            host = host,
            port = port,
            serverId = serverId
        )
        emitPeers()
    }

    private fun extractPreferredHost(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val addresses = info.hostAddresses
            val ipv4 = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            val chosen = ipv4 ?: addresses.firstOrNull { !it.isLoopbackAddress }
            if (chosen?.hostAddress != null) return chosen.hostAddress
        }
        @Suppress("DEPRECATION")
        return info.host?.hostAddress
    }

    private fun emitPeers() {
        _peers.value = peerMap.values.sortedBy { it.deviceName.lowercase() }
    }

    companion object {
        private const val TAG = "LanSyncDiscovery"
        const val SERVICE_TYPE = "_lumibooks._tcp."
        private const val ATTR_VER = "ver"
        private const val ATTR_DEVICE = "device"
        private const val ATTR_SERVER_ID = "sid"
    }
}
