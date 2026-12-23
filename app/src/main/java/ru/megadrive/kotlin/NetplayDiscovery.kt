package ru.megadrive.kotlin

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable

/** Автоматический поиск других устройств Drivegen в текущей локальной сети. */
data class DiscoveredNetplayPeer(
    val name: String,
    val hostAddress: String,
    val port: Int
)

class NetplayDiscovery(context: Context) : Closeable {
    private val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val mutablePeers = MutableStateFlow<List<DiscoveredNetplayPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredNetplayPeer>> = mutablePeers.asStateFlow()

    @Volatile private var discoveryStarted = false
    @Volatile private var registrationStarted = false
    private var registrationListener: NsdManager.RegistrationListener? = null

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) { discoveryStarted = true }
        override fun onDiscoveryStopped(serviceType: String) { discoveryStarted = false }
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { discoveryStarted = false }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            runCatching { manager.stopServiceDiscovery(this) }
            discoveryStarted = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!serviceInfo.serviceType.startsWith(SERVICE_TYPE)) return
            runCatching {
                manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val address = info.host?.hostAddress ?: return
                        if (info.port !in 1..65535) return
                        val peer = DiscoveredNetplayPeer(info.serviceName, address, info.port)
                        mutablePeers.value = (mutablePeers.value.filterNot { it.name == peer.name } + peer)
                            .sortedBy { it.name.lowercase() }
                    }
                })
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            mutablePeers.value = mutablePeers.value.filterNot { it.name == serviceInfo.serviceName }
        }
    }

    fun startDiscovery() {
        if (discoveryStarted) return
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
    }

    fun registerHost() {
        if (registrationStarted) return
        val info = NsdServiceInfo().apply {
            serviceName = serviceName()
            serviceType = SERVICE_TYPE
            port = 27888
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) { registrationStarted = true }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { registrationStarted = false }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { registrationStarted = false }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { registrationStarted = false }
        }
        registrationListener = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun unregisterHost() {
        val listener = registrationListener ?: return
        registrationListener = null
        registrationStarted = false
        runCatching { manager.unregisterService(listener) }
    }

    override fun close() {
        unregisterHost()
        if (discoveryStarted) runCatching { manager.stopServiceDiscovery(discoveryListener) }
        discoveryStarted = false
        mutablePeers.value = emptyList()
    }

    private fun serviceName(): String {
        val model = Build.MODEL.orEmpty().replace(Regex("[^A-Za-z0-9_-]"), "-").take(18)
        return "Drivegen-$model-${(System.nanoTime() and 0xFFFF).toString(16)}"
    }

    companion object {
        private const val SERVICE_TYPE = "_drivegen._udp."
    }
}
