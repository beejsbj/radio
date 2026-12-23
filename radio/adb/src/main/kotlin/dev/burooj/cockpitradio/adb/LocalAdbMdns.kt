package dev.burooj.cockpitradio.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Discovers THIS device's own local wireless debugging mDNS ports via [NsdManager].
 *
 * Filters resolved services to IP addresses belonging to this device and verifies the port
 * is currently bound (matching Shizuku's AdbMdns behavior), so another phone on the same
 * LAN is never selected.
 */
class LocalAdbMdns(
    context: Context,
    private val serviceType: String,
    private val localAddresses: () -> Set<String> = ::deviceLocalAddresses,
    private val portInUse: (Int) -> Boolean = ::isLoopbackPortInUse,
) {
    private val nsdManager: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)
    private val multicastLock: WifiManager.MulticastLock? =
        runCatching {
            context.applicationContext
                .getSystemService(WifiManager::class.java)
                ?.createMulticastLock("radio_adb_mdns")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val lock = Any()
    private var running = false
    private var activeListener: NsdManager.DiscoveryListener? = null
    private var serviceName: String? = null
    private val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()

    private val _port = MutableStateFlow<Int?>(null)
    val port: StateFlow<Int?> = _port.asStateFlow()

    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private fun newDiscoveryListener(): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                Log.d(TAG, "mDNS discovery started: $type")
            }

            override fun onStartDiscoveryFailed(
                type: String,
                errorCode: Int,
            ) {
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        running = false
                    }
                }
                Log.w(TAG, "mDNS start discovery failed for $type: $errorCode")
            }

            override fun onDiscoveryStopped(type: String) {
                synchronized(lock) {
                    if (activeListener === this) activeListener = null
                }
                Log.d(TAG, "mDNS discovery stopped: $type")
            }

            override fun onStopDiscoveryFailed(
                type: String,
                errorCode: Int,
            ) {
                synchronized(lock) {
                    if (activeListener === this) activeListener = null
                }
                Log.w(TAG, "mDNS stop discovery failed for $type: $errorCode")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "mDNS service found: ${serviceInfo.serviceName} ($serviceType)")
                handleServiceFound(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        callbacks.remove(serviceInfo.serviceName)?.let { cb ->
                            runCatching { nsdManager?.unregisterServiceInfoCallback(cb) }
                        }
                    }
                    if (serviceInfo.serviceName == serviceName) {
                        serviceName = null
                        _port.value = null
                    }
                }
            }
        }

    fun start() {
        val manager = nsdManager ?: return
        val listener =
            synchronized(lock) {
                if (running) return
                running = true
                newDiscoveryListener().also { activeListener = it }
            }
        runCatching { multicastLock?.acquire() }
        runCatching {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { error ->
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
            synchronized(lock) {
                if (activeListener === listener) {
                    activeListener = null
                    running = false
                }
            }
            Log.w(TAG, "Could not start mDNS discovery for $serviceType", error)
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        val oldListener: NsdManager.DiscoveryListener?
        val toUnregister: List<NsdManager.ServiceInfoCallback>
        synchronized(lock) {
            running = false
            oldListener = activeListener
            activeListener = null
            resolveQueue.clear()
            resolving = false
            toUnregister = callbacks.values.toList()
            callbacks.clear()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            toUnregister.forEach { cb -> runCatching { manager.unregisterServiceInfoCallback(cb) } }
        }
        if (oldListener != null) {
            runCatching { manager.stopServiceDiscovery(oldListener) }
        }
        runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
    }

    fun restart() {
        stop()
        start()
    }

    fun clearCachedPort() {
        synchronized(lock) {
            serviceName = null
            _port.value = null
        }
    }

    suspend fun awaitPort(timeoutMs: Long): Int? {
        _port.value?.takeIf { portInUse(it) }?.let { return it }
        restart()
        return withTimeoutOrNull(timeoutMs) {
            port.filterNotNull().first()
        }
    }

    private fun handleServiceFound(info: NsdServiceInfo) {
        val manager = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb =
                object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit

                    override fun onServiceUpdated(updated: NsdServiceInfo) {
                        val hostAddresses = updated.hostAddresses.mapNotNull { it.hostAddress }.toSet()
                        onResolved(updated.serviceName, hostAddresses, updated.port)
                    }

                    override fun onServiceLost() {
                        synchronized(lock) {
                            if (info.serviceName == serviceName) {
                                serviceName = null
                                _port.value = null
                            }
                        }
                    }

                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
            synchronized(lock) {
                callbacks.remove(info.serviceName)?.let { old ->
                    runCatching { manager.unregisterServiceInfoCallback(old) }
                }
                callbacks[info.serviceName] = cb
            }
            runCatching { manager.registerServiceInfoCallback(info, callbackExecutor, cb) }
        } else {
            synchronized(lock) {
                resolveQueue.addLast(info)
                resolveNextLocked(manager)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNextLocked(manager: NsdManager) {
        if (resolving || !running) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        Log.d(TAG, "mDNS resolve failed for ${serviceInfo.serviceName}: $errorCode")
                        synchronized(lock) {
                            resolving = false
                            resolveNextLocked(manager)
                        }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host?.hostAddress
                        onResolved(resolved.serviceName, setOfNotNull(host), resolved.port)
                        synchronized(lock) {
                            resolving = false
                            resolveNextLocked(manager)
                        }
                    }
                },
            )
        }.onFailure {
            resolving = false
            resolveNextLocked(manager)
        }
    }

    private fun onResolved(
        name: String,
        hostAddresses: Set<String>,
        resolvedPort: Int,
    ) {
        if (resolvedPort !in 1..65535) return
        val ownAddresses = localAddresses()
        val isLocal = hostAddresses.any { it in ownAddresses || it == LOOPBACK_IPV4 || it == LOOPBACK_IPV6 }
        if (!isLocal) {
            Log.d(TAG, "Ignoring non-local mDNS service $name at $hostAddresses:$resolvedPort")
            return
        }
        if (!portInUse(resolvedPort)) {
            Log.d(TAG, "Ignoring unbound mDNS port $resolvedPort for $name")
            return
        }
        synchronized(lock) {
            if (!running) return
            if (serviceName == name && _port.value == resolvedPort) return
            serviceName = name
            _port.value = resolvedPort
        }
        Log.i(TAG, "Discovered local $serviceType on 127.0.0.1:$resolvedPort ($name)")
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        private const val TAG = "RadioAdbMdns"
        private const val LOOPBACK_IPV4 = "127.0.0.1"
        private const val LOOPBACK_IPV6 = "::1"

        fun deviceLocalAddresses(): Set<String> =
            runCatching {
                NetworkInterface
                    .getNetworkInterfaces()
                    ?.asSequence()
                    ?.flatMap { it.inetAddresses.asSequence() }
                    ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                    ?.toSet()
                    .orEmpty()
            }.getOrDefault(emptySet())

        fun isLoopbackPortInUse(port: Int): Boolean =
            try {
                ServerSocket().use { socket ->
                    socket.bind(InetSocketAddress(LOOPBACK_IPV4, port), 1)
                    false
                }
            } catch (_: IOException) {
                true
            }
    }
}
