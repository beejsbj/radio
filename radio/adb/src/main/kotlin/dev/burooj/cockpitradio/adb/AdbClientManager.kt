package dev.burooj.cockpitradio.adb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

/**
 * Pure JVM-friendly port selection logic, unit-tested independently from Android NsdManager.
 */
internal object AdbPortResolver {
    fun chooseReachable(
        mdnsPort: Int?,
        fixedTcpPort: Int?,
        fixedPortMatchesBoot: Boolean,
        lastConnectPort: Int?,
        defaultFixedPort: Int,
        isReachable: (Int) -> Boolean,
    ): Pair<Int, AdbPortSource>? {
        val candidates =
            buildList {
                if (mdnsPort != null) add(mdnsPort to AdbPortSource.MDNS)
                if (fixedTcpPort != null && fixedPortMatchesBoot) add(fixedTcpPort to AdbPortSource.TCP_FIXED)
                if (lastConnectPort != null) add(lastConnectPort to AdbPortSource.LAST_KNOWN)
                add(defaultFixedPort to AdbPortSource.TCP_FIXED)
            }
        val seen = mutableSetOf<Int>()
        for ((port, source) in candidates) {
            if (port !in 1..65535 || !seen.add(port)) continue
            if (isReachable(port)) return port to source
        }
        return null
    }
}

private class RadioAdbConnectionManager(
    private val keyStore: SecureAdbKeyStore,
) : AbsAdbConnectionManager() {
    init {
        setApi(Build.VERSION.SDK_INT)
        setHostAddress(AdbClientManager.LOOPBACK)
        setTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        setThrowOnUnauthorised(true)
    }

    override fun getPrivateKey(): PrivateKey = keyStore.loadOrCreateIdentity().privateKey

    override fun getCertificate(): Certificate = keyStore.loadOrCreateIdentity().certificate

    override fun getDeviceName(): String = "Radio"

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 5L
    }
}

/**
 * Manages Radio's own built-in ADB client (libadb-android) talking to the phone's local adbd on 127.0.0.1.
 */
class AdbClientManager(
    context: Context,
    private val keyStore: SecureAdbKeyStore =
        SecureAdbKeyStore(FileAdbKeyBlobStore(context), AndroidKeystoreAdbKeyCipher()),
    private val stateStore: AdbStateStore = SharedPreferencesAdbStateStore(context),
    private val connectMdns: LocalAdbMdns = LocalAdbMdns(context, LocalAdbMdns.TLS_CONNECT),
    private val portReachable: (Int) -> Boolean = ::isLocalAdbPortReachable,
) {
    private val appContext = context.applicationContext
    private val connectionLock = Mutex()
    private val manager = RadioAdbConnectionManager(keyStore)

    @Volatile
    private var activePort: Int? = null

    @Volatile
    private var cachedAvailability: AdbAvailability = AdbAvailability.NotPaired()

    private val _status = MutableStateFlow(snapshot())
    val status: StateFlow<AdbStatusSnapshot> = _status.asStateFlow()

    @Volatile
    private var pairingActive = false

    init {
        connectMdns.start()
        refreshCachedAvailabilityNoNetwork()
    }

    fun startDiscovery() {
        connectMdns.start()
    }

    fun stopDiscovery() {
        connectMdns.stop()
    }

    fun setPairingActive(active: Boolean) {
        pairingActive = active
        emitStatus()
    }

    fun isWriteSecureSettingsGranted(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Checks whether built-in ADB can currently accept commands.
     * Avoids NetworkOnMainThreadException by returning the last cached result on the main thread.
     */
    fun availability(): AdbAvailability {
        val result =
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshCachedAvailabilityNoNetwork()
            } else {
                probeAvailability()
            }
        cachedAvailability = result
        emitStatus()
        return result
    }

    fun snapshot(): AdbStatusSnapshot =
        AdbStatusSnapshot(
            paired = stateStore.paired,
            availability = cachedAvailability,
            connectPort = activePort ?: connectMdns.port.value ?: stateStore.lastConnectPort,
            fixedTcpPort = stateStore.fixedTcpPort?.takeIf { isFixedPortCurrentBoot() },
            writeSecureSettingsGranted = isWriteSecureSettingsGranted(),
            pairingActive = pairingActive,
            lastError = keyStore.lastError ?: stateStore.lastError,
        )

    private fun refreshCachedAvailabilityNoNetwork(): AdbAvailability {
        val keyErr = keyStore.lastError
        if (keyErr != null) return AdbAvailability.KeyError(keyErr)
        if (!stateStore.paired) return AdbAvailability.NotPaired()
        val knownPort =
            activePort
                ?: connectMdns.port.value
                ?: stateStore.fixedTcpPort?.takeIf { isFixedPortCurrentBoot() }
        if (knownPort != null) {
            return AdbAvailability.Ready(knownPort, sourceForPort(knownPort))
        }
        return if (isAdbWifiEnabled() == false) {
            AdbAvailability.WirelessDebuggingOff()
        } else {
            AdbAvailability.ConnectPortUnknown()
        }
    }

    private fun probeAvailability(): AdbAvailability {
        val keyErr = keyStore.lastError
        if (keyErr != null) return AdbAvailability.KeyError(keyErr)
        if (!stateStore.paired) return AdbAvailability.NotPaired()
        val resolved = resolveConnectPort()
        if (resolved != null) {
            return AdbAvailability.Ready(resolved.first, resolved.second)
        }
        return if (isAdbWifiEnabled() == false) {
            AdbAvailability.WirelessDebuggingOff()
        } else {
            AdbAvailability.ConnectPortUnknown()
        }
    }

    fun resolveConnectPort(): Pair<Int, AdbPortSource>? =
        AdbPortResolver.chooseReachable(
            mdnsPort = connectMdns.port.value,
            fixedTcpPort = stateStore.fixedTcpPort,
            fixedPortMatchesBoot = isFixedPortCurrentBoot(),
            lastConnectPort = stateStore.lastConnectPort,
            defaultFixedPort = DEFAULT_FIXED_TCP_PORT,
            isReachable = portReachable,
        )

    suspend fun refreshStatus(forceRestartDiscovery: Boolean = false): AdbStatusSnapshot =
        withContext(Dispatchers.IO) {
            if (forceRestartDiscovery && connectMdns.port.value == null) {
                connectMdns.restart()
            } else {
                connectMdns.start()
            }
            cachedAvailability = probeAvailability()
            if (cachedAvailability.isReady && !isWriteSecureSettingsGranted()) {
                grantWriteSecureSettings()
            }
            emitStatus()
            snapshot()
        }

    fun recordConnectPort(port: Int) {
        if (port !in 1..65535) return
        if (stateStore.lastConnectPort != port) {
            stateStore.lastConnectPort = port
            Log.i(TAG, "Recorded Wireless debugging connect port $port")
            emitStatus()
        }
    }

    suspend fun pair(
        pairingCode: String,
        pairingPort: Int,
    ): Result<PairOutcome> =
        withContext(Dispatchers.IO) {
            val code = pairingCode.filter { it.isDigit() }
            if (code.length != PAIRING_CODE_LENGTH) {
                return@withContext Result.failure(
                    IllegalArgumentException("Pairing code must be 6 digits (got ${code.length})"),
                )
            }
            if (pairingPort !in 1..65535) {
                return@withContext Result.failure(
                    IllegalArgumentException("Invalid pairing port: $pairingPort"),
                )
            }
            runCatching {
                keyStore.loadOrCreateIdentity()
                Log.i(TAG, "Pairing with 127.0.0.1:$pairingPort")
                val ok = manager.pair(LOOPBACK, pairingPort, code)
                check(ok) { "adbd rejected the pairing code" }
                stateStore.paired = true
                stateStore.lastError = null
                resetClientLocked()
                val connectPort =
                    connectMdns.awaitPort(POST_PAIR_DISCOVERY_TIMEOUT_MS)
                        ?: stateStore.lastConnectPort?.takeIf(portReachable)
                var grantedSecureSettings = isWriteSecureSettingsGranted()
                if (connectPort != null) {
                    stateStore.lastConnectPort = connectPort
                    if (!grantedSecureSettings) {
                        grantedSecureSettings = grantWriteSecureSettings().isSuccess
                    }
                    // Avoid automatic 7-day revocation of wireless debugging authorizations.
                    runCatching { runShell("settings put global adb_allowed_connection_time 0") }
                }
                cachedAvailability = probeAvailability()
                emitStatus()
                PairOutcome(connectPort = connectPort, writeSecureSettingsGranted = grantedSecureSettings)
            }.onFailure { error ->
                val message = error.message ?: error.javaClass.simpleName
                stateStore.lastError = message
                Log.w(TAG, "Pairing failed on port $pairingPort: $message", error)
                cachedAvailability = probeAvailability()
                emitStatus()
            }
        }

    suspend fun openShell(command: String): ShellV2Stream =
        withContext(Dispatchers.IO) {
            connectionLock.withLock {
                val firstTarget =
                    resolveConnectPort()
                        ?: connectMdns.awaitPort(CONNECT_DISCOVERY_TIMEOUT_MS)?.let { it to AdbPortSource.MDNS }
                        ?: throw IOException(probeAvailability().unavailableMessage())

                try {
                    ensureConnectedLocked(firstTarget.first)
                    val stream = manager.openStream("shell,v2,raw:$command")
                    ShellV2Stream(stream.openInputStream(), stream)
                } catch (e: AdbPairingRequiredException) {
                    handleAuthFailureLocked(e)
                    throw IOException(
                        AdbAvailability.KeyError(e.message ?: "adbd rejected Radio's key").unavailableMessage(),
                        e,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ADB openShell failed on port ${firstTarget.first}; retrying once", e)
                    resetClientLocked()
                    val retryTarget =
                        resolveConnectPort()
                            ?: connectMdns.awaitPort(CONNECT_DISCOVERY_TIMEOUT_MS)?.let { it to AdbPortSource.MDNS }
                            ?: throw IOException(probeAvailability().unavailableMessage(), e)
                    try {
                        ensureConnectedLocked(retryTarget.first)
                        val stream = manager.openStream("shell,v2,raw:$command")
                        ShellV2Stream(stream.openInputStream(), stream)
                    } catch (auth: AdbPairingRequiredException) {
                        handleAuthFailureLocked(auth)
                        throw IOException(
                            AdbAvailability.KeyError(auth.message ?: "adbd rejected Radio's key").unavailableMessage(),
                            auth,
                        )
                    }
                }
            }
        }

    suspend fun runShell(command: String): String =
        withContext(Dispatchers.IO) {
            openShell(command).use { stream ->
                val response = stream.readAll()
                if (response.exitCode != 0) {
                    val detail = response.allOutput.trim().ifEmpty { "exit code ${response.exitCode}" }
                    throw IOException("ADB command failed (${response.exitCode}): $detail")
                }
                response.output
            }
        }

    suspend fun grantWriteSecureSettings(): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (isWriteSecureSettingsGranted()) return@withContext Result.success(Unit)
            runCatching {
                runShell("pm grant ${appContext.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
                check(isWriteSecureSettingsGranted()) { "WRITE_SECURE_SETTINGS was not granted after pm grant" }
                emitStatus()
            }.onFailure { error ->
                Log.w(TAG, "Could not grant WRITE_SECURE_SETTINGS", error)
            }
        }

    /**
     * Switches local adbd to a fixed TCP port (default 5555) until the next reboot so ADB
     * commands survive Wi-Fi turning off (which stops Android's wireless debugging TLS service).
     *
     * Note: on Android, `adbd` tcpip mode listens on all interfaces (`0.0.0.0:port`), not just
     * loopback. `ro.adb.secure=1` still requires an authorized RSA key from any peer.
     */
    suspend fun switchToFixedTcpPort(port: Int = DEFAULT_FIXED_TCP_PORT): Result<Int> =
        withContext(Dispatchers.IO) {
            connectionLock.withLock {
                runCatching {
                    val target =
                        resolveConnectPort()
                            ?: throw IOException(probeAvailability().unavailableMessage())
                    ensureConnectedLocked(target.first)
                    manager.openStream("tcpip:$port").use { stream ->
                        runCatching { stream.openInputStream().readBytes() }
                    }
                    resetClientLocked()
                    var ready = false
                    repeat(TCPIP_WAIT_ATTEMPTS) {
                        if (portReachable(port)) {
                            ready = true
                            return@repeat
                        }
                        Thread.sleep(TCPIP_WAIT_STEP_MS)
                    }
                    check(ready) { "adbd did not start listening on 127.0.0.1:$port" }
                    ensureConnectedLocked(port)
                    val verifyStream = manager.openStream("shell,v2,raw:id -u")
                    val response = ShellV2Stream(verifyStream.openInputStream(), verifyStream).use { it.readAll() }
                    check(response.exitCode == 0 && response.output.trim() == "2000") {
                        "Verification on 127.0.0.1:$port failed: exit=${response.exitCode} out=${response.output}"
                    }
                    stateStore.fixedTcpPort = port
                    stateStore.fixedTcpBootId = currentBootId()
                    stateStore.lastConnectPort = port
                    stateStore.lastError = null
                    cachedAvailability = AdbAvailability.Ready(port, AdbPortSource.TCP_FIXED)
                    emitStatus()
                    port
                }.onFailure { error ->
                    val message = error.message ?: error.javaClass.simpleName
                    stateStore.lastError = message
                    Log.w(TAG, "Failed to switch adbd to tcpip:$port: $message", error)
                    cachedAvailability = probeAvailability()
                    emitStatus()
                }
            }
        }

    fun clearKeyAndState() {
        resetClientLocked()
        keyStore.clear()
        stateStore.clear()
        cachedAvailability = AdbAvailability.NotPaired()
        emitStatus()
    }

    /**
     * Best-effort boot hook: tries to re-enable wireless debugging (`adb_wifi_enabled = 1`)
     * using WRITE_SECURE_SETTINGS on Android 12+ (unlike Shizuku, which gates this to 13+).
     * Returns whether the setting read back as enabled.
     */
    fun tryEnableWirelessDebuggingOnBoot(): Boolean {
        if (!isWriteSecureSettingsGranted()) {
            Log.i(TAG, "Boot check: WRITE_SECURE_SETTINGS not granted; cannot enable wireless debugging")
            return false
        }
        return try {
            val cr = appContext.contentResolver
            val wrote = Settings.Global.putInt(cr, ADB_WIFI_ENABLED_KEY, 1)
            val readBack = Settings.Global.getInt(cr, ADB_WIFI_ENABLED_KEY, -1)
            Log.i(TAG, "Boot check: putInt($ADB_WIFI_ENABLED_KEY, 1)=$wrote, readBack=$readBack")
            connectMdns.start()
            readBack == 1
        } catch (e: SecurityException) {
            Log.w(TAG, "Boot check: SecurityException writing $ADB_WIFI_ENABLED_KEY", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "Boot check: failed to enable wireless debugging", e)
            false
        }
    }

    fun isAdbWifiEnabled(): Boolean? =
        runCatching {
            Settings.Global.getInt(appContext.contentResolver, ADB_WIFI_ENABLED_KEY, -1)
        }.getOrNull()?.takeIf { it == 0 || it == 1 }?.let { it == 1 }

    private fun ensureConnectedLocked(port: Int) {
        if (activePort == port && manager.isConnected) return
        resetClientLocked()
        val ok = manager.connect(LOOPBACK, port)
        check(ok) { "Could not connect to local adbd at 127.0.0.1:$port" }
        activePort = port
        stateStore.lastConnectPort = port
        stateStore.lastError = null
        cachedAvailability = AdbAvailability.Ready(port, sourceForPort(port))
        emitStatus()
    }

    private fun sourceForPort(port: Int): AdbPortSource =
        when {
            port == stateStore.fixedTcpPort && isFixedPortCurrentBoot() -> AdbPortSource.TCP_FIXED
            port == connectMdns.port.value -> AdbPortSource.MDNS
            else -> AdbPortSource.LAST_KNOWN
        }

    private fun resetClientLocked() {
        activePort = null
        runCatching { manager.disconnect() }
    }

    private fun handleAuthFailureLocked(error: Throwable) {
        resetClientLocked()
        val message = error.message ?: "adbd rejected Radio's key"
        stateStore.lastError = message
        stateStore.paired = false
        cachedAvailability = AdbAvailability.KeyError(message)
        emitStatus()
    }

    private fun isFixedPortCurrentBoot(): Boolean {
        val saved = stateStore.fixedTcpBootId ?: return false
        return saved == currentBootId()
    }

    private fun currentBootId(): String? =
        runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT).toString()
        }.getOrNull()

    private fun emitStatus() {
        _status.value = snapshot()
    }

    data class PairOutcome(
        val connectPort: Int?,
        val writeSecureSettingsGranted: Boolean,
    )

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_FIXED_TCP_PORT = 5555
        const val ADB_WIFI_ENABLED_KEY = "adb_wifi_enabled"
        private const val TAG = "RadioAdbClient"
        private const val PAIRING_CODE_LENGTH = 6
        private const val POST_PAIR_DISCOVERY_TIMEOUT_MS = 2_000L
        private const val CONNECT_DISCOVERY_TIMEOUT_MS = 3_000L
        private const val TCPIP_WAIT_ATTEMPTS = 25
        private const val TCPIP_WAIT_STEP_MS = 200L

        fun isLocalAdbPortReachable(port: Int): Boolean =
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(LOOPBACK, port), 150)
                    true
                }
            } catch (_: IOException) {
                false
            }
    }
}
