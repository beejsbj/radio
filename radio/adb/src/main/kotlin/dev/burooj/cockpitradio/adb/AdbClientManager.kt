package dev.burooj.cockpitradio.adb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbNotConnectedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.AdbStreamRefusedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure JVM-friendly port selection logic, unit-tested independently from Android NsdManager.
 *
 * There is no guess at 5555: the fixed port is used only after Radio itself switched it on.
 */
internal object AdbPortResolver {
    fun chooseReachable(
        mdnsPort: Int?,
        fixedTcpPort: Int?,
        fixedPortMatchesBoot: Boolean,
        lastConnectPort: Int?,
        isReachable: (Int) -> Boolean,
    ): Pair<Int, AdbPortSource>? {
        val candidates =
            buildList {
                if (mdnsPort != null) add(mdnsPort to AdbPortSource.MDNS)
                if (fixedTcpPort != null && fixedPortMatchesBoot) add(fixedTcpPort to AdbPortSource.TCP_FIXED)
                // The fixed port is also the last known one, and a reboot ends it in both roles.
                val endedByReboot = lastConnectPort == fixedTcpPort && !fixedPortMatchesBoot
                if (lastConnectPort != null && !endedByReboot) add(lastConnectPort to AdbPortSource.LAST_KNOWN)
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
        setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        setThrowOnUnauthorised(true)
    }

    fun setConnectTimeoutMs(timeoutMs: Long) {
        setTimeout(timeoutMs, TimeUnit.MILLISECONDS)
    }

    override fun getPrivateKey(): PrivateKey = keyStore.loadOrCreateIdentity().privateKey

    override fun getCertificate(): Certificate = keyStore.loadOrCreateIdentity().certificate

    override fun getDeviceName(): String = "Radio"

    companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val SCAN_CONNECT_TIMEOUT_MS = 1_500L
    }
}

/** Asks for a real terminal of [type], for example `xterm-256color`. An empty command then starts a login shell. */
class AdbTerminal(
    type: String,
) {
    /** A comma or colon in the type would end it early and become part of the request. */
    internal val service = "shell,v2,TERM=${type.filter { it.isLetterOrDigit() || it in "-_.+" }.ifEmpty { "dumb" }},pty"
}

/** The connection broke after the request may have reached adbd, so the command may have run. */
class AdbOutcomeUnknownException(
    cause: Throwable,
) : IOException(
        "The outcome is unknown: ADB dropped while starting the command, so it may or may not have run. " +
            "It was not run again; check before you repeat it.",
        cause,
    )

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
    private val readGlobalSetting: (String) -> String? = { key ->
        Settings.Global.getString(context.applicationContext.contentResolver, key)
    },
    private val writeGlobalSetting: (String, String?) -> Boolean = { key, value ->
        Settings.Global.putString(context.applicationContext.contentResolver, key, value)
    },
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
        // Do NOT start mDNS discovery here: idle processes must not hold a MulticastLock.
        refreshCachedAvailabilityNoNetwork()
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
        val keyErr = keyStore.currentError()
        if (keyErr != null) return AdbAvailability.KeyError(keyErr)
        if (!stateStore.paired) return AdbAvailability.NotPaired()
        if (activePort == null || !manager.isConnected) {
            val resolved = resolveConnectPort()
            // With Wireless debugging off only the fixed port can be adbd; anything else on an old port is not.
            val canBeAdbd = resolved?.second == AdbPortSource.TCP_FIXED || isAdbWifiEnabled() != false
            if (resolved != null && canBeAdbd) return AdbAvailability.Ready(resolved.first, resolved.second)
        } else {
            activePort?.let { return AdbAvailability.Ready(it, sourceForPort(it)) }
        }
        return when {
            !isWifiConnected() -> {
                AdbAvailability.WirelessDebuggingOff("No Wi-Fi connection, so Wireless debugging cannot run.")
            }

            isAdbWifiEnabled() == false -> {
                AdbAvailability.WirelessDebuggingOff()
            }

            else -> {
                AdbAvailability.ConnectPortUnknown()
            }
        }
    }

    fun resolveConnectPort(): Pair<Int, AdbPortSource>? =
        AdbPortResolver.chooseReachable(
            mdnsPort = connectMdns.port.value,
            fixedTcpPort = stateStore.fixedTcpPort,
            fixedPortMatchesBoot = isFixedPortCurrentBoot(),
            lastConnectPort = stateStore.lastConnectPort,
            isReachable = portReachable,
        )

    suspend fun refreshStatus(forceRestartDiscovery: Boolean = false): AdbStatusSnapshot =
        withContext(Dispatchers.IO) {
            if (forceRestartDiscovery && stateStore.paired) {
                // Bounded lookup: always stops mDNS and releases MulticastLock when done.
                connectMdns.awaitPort(CONNECT_DISCOVERY_TIMEOUT_MS, stopAfter = true)?.let { port ->
                    recordConnectPort(port)
                }
                repairNow()
            }
            cachedAvailability = probeAvailability()
            if (cachedAvailability.isReady) {
                grantWriteSecureSettings()
                keepAuthorizations()
            }
            emitStatus()
            snapshot()
        }

    /**
     * Connects with Radio's key, looking for the port and repairing if needed. Unlike [refreshStatus], which only
     * sees that something answers on the port, success means that adbd took the key.
     */
    suspend fun connect(): Result<Unit> =
        withContext(Dispatchers.IO) {
            keyStore.currentError()?.let {
                return@withContext Result.failure(IOException(AdbAvailability.KeyError(it).unavailableMessage()))
            }
            if (!stateStore.paired) {
                return@withContext Result.failure(IOException(AdbAvailability.NotPaired().unavailableMessage()))
            }
            if (!isConnectedLocked()) {
                connectMdns.awaitPort(CONNECT_DISCOVERY_TIMEOUT_MS, stopAfter = true)?.let(::recordConnectPort)
            }
            val result = runCatching { connectionLock.withLock { connectLocked() } }
            ensureActive()
            if (result.isSuccess) refreshStatus() else emitStatus()
            result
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
                connectionLock.withLock {
                    keyStore.loadOrCreateIdentity()
                    Log.i(TAG, "Pairing with 127.0.0.1:$pairingPort")
                    val ok = manager.pair(LOOPBACK, pairingPort, code)
                    check(ok) { "adbd rejected the pairing code" }
                    stateStore.paired = true
                    stateStore.lastError = null
                    resetClientLocked()
                }
                // Post-pair discovery and grants run outside connectionLock so runShell cannot deadlock.
                connectMdns.awaitPort(POST_PAIR_DISCOVERY_TIMEOUT_MS, stopAfter = true)?.let(::recordConnectPort)
                // Some phones never report the connect service over mDNS; repair finds it on loopback.
                val connectPort = repairNow()
                var grantedSecureSettings = isWriteSecureSettingsGranted()
                if (connectPort != null) {
                    if (!grantedSecureSettings) {
                        grantedSecureSettings = grantWriteSecureSettings().isSuccess
                    }
                    keepAuthorizations()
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

    /** Connects, repairing if needed, and returns the port, or null when that is not possible right now. */
    private suspend fun repairNow(): Int? =
        connectionLock.withLock {
            if (!stateStore.paired || keyStore.currentError() != null) return@withLock null
            runCatching {
                connectLocked()
                activePort
            }.getOrNull()
        }

    /**
     * Starts [command] at most once. Throws [AdbOutcomeUnknownException] when the connection broke
     * after the request may have reached adbd, because running it again could run it twice.
     *
     * With [onlyIfConnected] it never connects or repairs, which could switch Wireless debugging back on.
     */
    suspend fun openShell(
        command: String,
        onlyIfConnected: Boolean = false,
        terminal: AdbTerminal? = null,
    ): ShellV2Stream {
        var opened: ShellV2Stream? = null
        try {
            return withContext(Dispatchers.IO) {
                connectionLock.withLock {
                    keyStore.currentError()?.let { throw IOException(AdbAvailability.KeyError(it).unavailableMessage()) }
                    if (!stateStore.paired) throw IOException(AdbAvailability.NotPaired().unavailableMessage())
                    if (!onlyIfConnected) {
                        connectLocked()
                    } else if (!isConnectedLocked()) {
                        throw IOException("ADB is not connected")
                    }
                    val service = terminal?.service ?: "shell,v2,raw"
                    val stream = startLocked("$service:$command", mayRetry = !onlyIfConnected)
                    ShellV2Stream(AdbStreamInput(stream), stream.openOutputStream(), stream).also { opened = it }
                }
            }
        } catch (e: CancellationException) {
            // The caller left as the command started and never got the stream, so nobody else can end it.
            opened?.let { runCatching { it.close() } }
            throw e
        }
    }

    private fun isConnectedLocked() = activePort != null && manager.isConnected

    /**
     * Leaves a proven connection to this phone's adbd in place, repairing the port if it has moved.
     * A live connection is kept whatever a port check would say: other commands are running on it.
     */
    private suspend fun connectLocked() {
        if (isConnectedLocked()) return
        val target = resolveConnectPort()
        if (target == null) {
            repairAndConnectLocked(excluding = emptySet())
            return
        }
        try {
            ensureConnectedLocked(target.first, target.second)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed connect never clears `paired`: any local listener may be sitting on a stale port.
            Log.w(TAG, "ADB connect failed on port ${target.first}; attempting bounded self-repair", e)
            resetClientLocked()
            repairAndConnectLocked(
                excluding = setOf(target.first),
                rejectedBefore = if (e is AdbPairingRequiredException) 1 else 0,
                cause = e,
            )
        }
    }

    private suspend fun startLocked(
        destination: String,
        mayRetry: Boolean,
    ): AdbStream =
        try {
            openLocked(destination, OPEN_TIMEOUT_MS)
        } catch (e: AdbNotConnectedException) {
            // Nothing was sent, so this is the one failure that is safe to try again.
            resetClientLocked()
            if (!mayRetry) throw e
            connectLocked()
            startLocked(destination, mayRetry = false)
        } catch (e: AdbStreamRefusedException) {
            // adbd said no to this one command. The connection still works and others are using it.
            throw IOException("ADB refused to start the command, so it did not run", e)
        } catch (e: IOException) {
            resetClientLocked()
            throw AdbOutcomeUnknownException(e)
        }

    /** adbd can stop answering without closing the connection, so every open is bounded. */
    private suspend fun openLocked(
        destination: String,
        timeoutMs: Long,
    ): AdbStream =
        withTimeoutOrNull(timeoutMs) { runInterruptible { manager.openStream(destination) } }
            ?: throw SocketTimeoutException("adbd did not answer within ${timeoutMs}ms")

    suspend fun runShell(
        command: String,
        timeoutMs: Long = DEFAULT_RUN_SHELL_TIMEOUT_MS,
        onlyIfConnected: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) {
            val stream = openShell(command, onlyIfConnected)
            val timedOut = AtomicBoolean(false)
            // Closing the stream is what ends a blocked read, so it happens when the caller gives up too.
            val watchdog =
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    // not IO: stuck reads could hold every thread
                    try {
                        delay(timeoutMs)
                        timedOut.set(true)
                    } finally {
                        stream.close()
                    }
                }
            try {
                stream.use { s ->
                    val response = s.readAll()
                    if (response.exitCode != 0) {
                        val detail = response.allOutput.trim().ifEmpty { "exit code ${response.exitCode}" }
                        throw IOException("ADB command failed (${response.exitCode}): $detail")
                    }
                    response.output
                }
            } catch (e: Exception) {
                ensureActive() // the caller gave up: that closed the stream, so it is no failure of the command
                if (timedOut.get()) {
                    throw IOException("ADB command timed out after ${timeoutMs}ms", e)
                }
                throw e
            } finally {
                watchdog.cancel()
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
                    connectLocked()
                    openLocked("tcpip:$port", OPEN_TIMEOUT_MS).use { stream ->
                        withTimeoutOrNull(PROOF_TIMEOUT_MS) {
                            runInterruptible { runCatching { AdbStreamInput(stream).readBytes() } }
                        }
                    }
                    resetClientLocked()
                    var ready = false
                    for (attempt in 0 until TCPIP_WAIT_ATTEMPTS) {
                        if (portReachable(port)) {
                            ready = true
                            break
                        }
                        delay(TCPIP_WAIT_STEP_MS)
                    }
                    check(ready) { "adbd did not start listening on 127.0.0.1:$port" }
                    ensureConnectedLocked(port, AdbPortSource.TCP_FIXED)
                    val response = readShellLocked("id -u")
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

    /**
     * Forgets Radio's key and puts back the authorization expiry it changed. When the key file cannot
     * be deleted Radio stays paired and says so, because the same key would come back next time.
     */
    suspend fun clearKeyAndState() {
        withContext(Dispatchers.IO) {
            connectionLock.withLock {
                resetClientLocked()
                connectMdns.stop()
                connectMdns.clearCachedPort()
                try {
                    keyStore.clear()
                } catch (e: IOException) {
                    Log.w(TAG, "Could not clear the ADB key", e)
                    stateStore.lastError = "The key was not cleared: ${e.message}"
                    emitStatus()
                    return@withLock
                }
                val oldExpiry = stateStore.savedAuthExpiry
                val restored = oldExpiry == null || writeSetting(AUTH_EXPIRY_KEY, oldExpiry.ifEmpty { null })
                stateStore.clear()
                if (!restored) {
                    stateStore.savedAuthExpiry = oldExpiry
                    stateStore.lastError = "The key is cleared, but Radio could not put $AUTH_EXPIRY_KEY back."
                }
                cachedAvailability = AdbAvailability.NotPaired()
                emitStatus()
            }
        }
    }

    /**
     * Stops Android from dropping Radio's key 7 days after pairing: it counts from the pairing, not the
     * last use, for Wireless debugging. The setting covers every computer, so the old value is kept for
     * [clearKeyAndState].
     */
    private suspend fun keepAuthorizations() {
        val current = runCatching { readGlobalSetting(AUTH_EXPIRY_KEY) }.getOrNull()
        if (current == NEVER_EXPIRES) return
        val written =
            writeSetting(AUTH_EXPIRY_KEY, NEVER_EXPIRES) ||
                runCatching { runShell("settings put global $AUTH_EXPIRY_KEY $NEVER_EXPIRES") }.isSuccess
        if (!written) {
            stateStore.lastError =
                "Android will forget Radio's ADB key 7 days after pairing: $AUTH_EXPIRY_KEY was not set."
        } else if (stateStore.savedAuthExpiry == null) {
            stateStore.savedAuthExpiry = current.orEmpty()
        }
    }

    private fun writeSetting(
        key: String,
        value: String?,
    ): Boolean =
        runCatching { writeGlobalSetting(key, value) }
            .onFailure { Log.w(TAG, "Could not write $key", it) }
            .getOrDefault(false)

    /**
     * Best-effort boot hook: tries to re-enable wireless debugging (`adb_wifi_enabled = 1`)
     * using WRITE_SECURE_SETTINGS on Android 12+ (unlike Shizuku, which gates this to 13+).
     * Does not start persistent mDNS discovery; on-demand self-repair handles discovery later.
     */
    fun tryEnableWirelessDebuggingOnBoot(): Boolean {
        if (!stateStore.paired) return false
        if (!isWriteSecureSettingsGranted()) {
            Log.i(TAG, "Boot check: WRITE_SECURE_SETTINGS not granted; cannot enable wireless debugging")
            return false
        }
        return setAdbWifiEnabled(true, reason = "boot")
    }

    /**
     * Lets Radio itself reach shared storage, which `scp` needs: the SSH server's file transfer runs as the app.
     * Returns whether Android accepted it.
     */
    suspend fun grantAllFilesAccess(): Boolean =
        runCatching { runShell("appops set ${appContext.packageName} MANAGE_EXTERNAL_STORAGE allow") }
            .onFailure { Log.w(TAG, "Could not grant all files access", it) }
            .isSuccess

    fun isAdbWifiEnabled(): Boolean? =
        when (runCatching { readGlobalSetting(ADB_WIFI_ENABLED_KEY) }.getOrNull()) {
            "1" -> true
            "0" -> false
            else -> null
        }

    private fun setAdbWifiEnabled(
        enabled: Boolean,
        reason: String,
    ): Boolean =
        try {
            val value = if (enabled) 1 else 0
            val cr = appContext.contentResolver
            val wrote = Settings.Global.putInt(cr, ADB_WIFI_ENABLED_KEY, value)
            val readBack = Settings.Global.getInt(cr, ADB_WIFI_ENABLED_KEY, -1)
            Log.i(TAG, "ADB wifi ($reason): putInt($ADB_WIFI_ENABLED_KEY, $value)=$wrote, readBack=$readBack")
            readBack == value
        } catch (e: SecurityException) {
            Log.w(TAG, "ADB wifi ($reason): SecurityException writing $ADB_WIFI_ENABLED_KEY", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "ADB wifi ($reason): failed to update $ADB_WIFI_ENABLED_KEY", e)
            false
        }

    private fun isWifiConnected(): Boolean =
        runCatching {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
            val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return true
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)

    private suspend fun repairAndConnectLocked(
        excluding: Set<Int>,
        rejectedBefore: Int = 0,
        cause: Throwable? = null,
    ) {
        val result =
            AdbSelfRepair.repair(
                budgetMs = REPAIR_BUDGET_MS,
                excludingPorts = excluding,
                rejectedBefore = rejectedBefore,
                isWifiConnected = ::isWifiConnected,
                isAdbWifiEnabled = ::isAdbWifiEnabled,
                hasWriteSecureSettings = ::isWriteSecureSettingsGranted,
                enableAdbWifi = { setAdbWifiEnabled(true, reason = "repair") },
                awaitMdnsPort = { timeoutMs ->
                    connectMdns.clearCachedPort()
                    connectMdns.awaitPort(timeoutMs, stopAfter = true)
                },
                ephemeralRange = AdbPortScanner.readEphemeralPortRange(),
                scanOpenPorts = { range, exclude, budgetMs ->
                    AdbPortScanner.scanOpenPorts(
                        range = range,
                        excludePorts = exclude,
                        budgetMs = budgetMs,
                    )
                },
                tryTlsConnect = ::tryConnectForRepairLocked,
            )
        when (result) {
            is AdbRepairResult.Recovered -> {
                Log.i(
                    TAG,
                    "Self-repair recovered local ADB on 127.0.0.1:${result.port} " +
                        "(${result.source.name.lowercase()}) in ${result.elapsedMs}ms",
                )
                stateStore.lastConnectPort = result.port
                stateStore.lastError = null
                cachedAvailability = AdbAvailability.Ready(result.port, result.source)
                emitStatus()
            }

            is AdbRepairResult.Failed -> {
                val msg = result.availability.unavailableMessage()
                Log.w(TAG, "Self-repair failed in ${result.elapsedMs}ms: $msg")
                stateStore.lastError = msg
                cachedAvailability = result.availability
                emitStatus()
                throw IOException(msg, cause)
            }
        }
    }

    /** Tries a port that mDNS or the scan offered. Failing leaves no connection behind. */
    private suspend fun tryConnectForRepairLocked(port: Int): RepairTlsProbeResult =
        try {
            connectProvenLocked(port, RadioAdbConnectionManager.SCAN_CONNECT_TIMEOUT_MS)
            RepairTlsProbeResult.Connected
        } catch (e: CancellationException) {
            throw e
        } catch (auth: AdbPairingRequiredException) {
            resetClientLocked()
            RepairTlsProbeResult.AuthRejected(auth.message ?: "pairing required on port $port")
        } catch (e: Exception) {
            resetClientLocked()
            RepairTlsProbeResult.Failed(e.message ?: e.javaClass.simpleName)
        }

    private suspend fun ensureConnectedLocked(
        port: Int,
        source: AdbPortSource = sourceForPort(port),
    ) {
        connectProvenLocked(
            port,
            RadioAdbConnectionManager.CONNECT_TIMEOUT_MS,
            fixedPort = source == AdbPortSource.TCP_FIXED,
        )
        stateStore.lastConnectPort = port
        stateStore.lastError = null
        cachedAvailability = AdbAvailability.Ready(port, source)
        emitStatus()
    }

    /**
     * Connects to 127.0.0.1:[port] and keeps the connection only if it really is the adb shell.
     * Completing the handshake proves nothing: any app can listen on a loopback port, speak ADB and
     * accept every key. Writing a fresh value into the global settings needs shell rights, and we
     * read it back ourselves.
     */
    private suspend fun connectProvenLocked(
        port: Int,
        timeoutMs: Long,
        fixedPort: Boolean = false,
    ) {
        resetClientLocked()
        manager.setConnectTimeoutMs(timeoutMs)
        // Only adbd's fixed port has a reason to ask for a signature outside TLS.
        manager.setAllowPlainAuth(fixedPort)
        var proven = false
        try {
            check(runInterruptible { manager.connect(LOOPBACK, port) }) { "Could not connect to local adbd at 127.0.0.1:$port" }
            val nonce = UUID.randomUUID().toString()
            readShellLocked("settings put global $PROOF_SETTING $nonce")
            check(readGlobalSetting(PROOF_SETTING) == nonce) {
                "The service on 127.0.0.1:$port is not this phone's adb shell"
            }
            readShellLocked("settings delete global $PROOF_SETTING")
            activePort = port
            proven = true
        } finally {
            if (!proven) resetClientLocked()
        }
    }

    /** One short command of our own on the current connection. */
    private suspend fun readShellLocked(command: String): ShellV2Result {
        val stream = openLocked("shell,v2,raw:$command", PROOF_TIMEOUT_MS)
        return withTimeoutOrNull(PROOF_TIMEOUT_MS) {
            runInterruptible { ShellV2Stream(AdbStreamInput(stream), closeable = stream).use { it.readAll() } }
        } ?: throw SocketTimeoutException("adbd did not finish within ${PROOF_TIMEOUT_MS}ms")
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
        const val PROOF_SETTING = "radio_adb_proof"
        const val AUTH_EXPIRY_KEY = "adb_allowed_connection_time"
        private const val NEVER_EXPIRES = "0"
        private const val TAG = "RadioAdbClient"
        private const val PAIRING_CODE_LENGTH = 6
        private const val POST_PAIR_DISCOVERY_TIMEOUT_MS = 2_000L
        private const val CONNECT_DISCOVERY_TIMEOUT_MS = 3_000L
        private const val REPAIR_BUDGET_MS = 10_000L
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val PROOF_TIMEOUT_MS = 3_000L
        private const val DEFAULT_RUN_SHELL_TIMEOUT_MS = 10_000L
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
