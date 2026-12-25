package dev.burooj.cockpitradio.ssh

import android.util.Log
import com.danielealbano.androidremotecontrolmcp.data.model.ServerLogEntry
import com.danielealbano.androidremotecontrolmcp.data.repository.ServerLogRepository
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.data.repository.log
import com.danielealbano.androidremotecontrolmcp.data.repository.logAuthFailure
import com.danielealbano.androidremotecontrolmcp.di.IoDispatcher
import com.danielealbano.androidremotecontrolmcp.mcp.ServerActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.BindException
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton
import dev.burooj.cockpitradio.adb.R as AdbR

private const val TAG = "RadioSsh"

data class SshStatus(
    val enabled: Boolean = false,
    val port: Int = SshStore.DEFAULT_PORT,
    val keys: List<AuthorizedSshKey> = emptyList(),
    /** The address it listens on, or null when it is not running. */
    val listeningOn: String? = null,
    /** What a client shows when it connects for the first time. */
    val hostKeyFingerprint: String? = null,
    /** Whether `scp` and `sftp` reach the phone's shared storage. */
    val reachesFiles: Boolean = false,
    val error: String? = null,
)

/** What SSH does when the MCP server starts and stops, as it runs only with it. */
interface SshLifecycle {
    fun onServerStart()

    fun onServerStop()
}

/** Where `scp` and `sftp` start, and the permission they need. */
interface SshFiles {
    val home: File

    fun isAllowed(): Boolean

    /** Asks Android for the permission through ADB. Does nothing when ADB is not ready. */
    suspend fun allow()
}

/** Changes to SSH; null leaves a setting as it is. */
data class SshChange(
    val enabled: Boolean? = null,
    val port: Int? = null,
    /** A public key line. It takes the place of the same key under another name. */
    val addKey: String? = null,
    /** A fingerprint, or the line itself. */
    val removeKey: String? = null,
)

/** Turns SSH on and off and keeps its keys. */
interface SshControl {
    val status: StateFlow<SshStatus>

    suspend fun refresh(): SshStatus

    /**
     * Makes all of [change], which ends the sessions, or throws [IllegalArgumentException] and makes none of it: for
     * a port an app cannot use, for what is not a public key, and for a key to remove that is not there.
     */
    suspend fun change(change: SshChange): SshStatus
}

@Singleton
class RadioSsh
    @Inject
    constructor(
        private val store: SshStore,
        private val hostKey: SshHostKey,
        private val shells: SshShells,
        private val files: SshFiles,
        private val settings: SettingsRepository,
        private val activity: ServerActivity,
        private val serverLog: ServerLogRepository,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : SshControl,
        SshLifecycle,
        SshSessionObserver {
        private data class Wanted(
            val host: String,
            val port: Int,
            val keys: List<String>,
        )

        private class Running(
            val server: RadioSshServer,
            val address: String,
            val settings: Wanted,
        )

        private val scope = CoroutineScope(SupervisorJob() + io)
        private val lock = Mutex()
        private val mutableStatus = MutableStateFlow(SshStatus())
        override val status: StateFlow<SshStatus> = mutableStatus.asStateFlow()

        @Volatile
        private var mcpServerRuns = false

        @Volatile
        private var running: Running? = null
        private var error: String? = null

        override fun onServerStart() {
            mcpServerRuns = true
            scope.launch { lock.withLock { apply() } }
        }

        override fun onServerStop() {
            mcpServerRuns = false
            // Now, not when the sessions have closed: the inactivity timer stops right after this.
            running?.server?.release()
            scope.launch {
                lock.withLock {
                    stop()
                    // The server may have started again by now.
                    apply()
                }
            }
        }

        override suspend fun refresh(): SshStatus = withContext(io) { lock.withLock { publish() } }

        override suspend fun change(change: SshChange): SshStatus =
            withContext(io) {
                lock.withLock {
                    // All of it is checked before any of it is stored.
                    change.port?.let {
                        require(it in PORTS) { "The port must be from ${PORTS.first} to ${PORTS.last}." }
                    }
                    var keys = store.authorizedKeys
                    change.removeKey?.trim()?.let { unwanted ->
                        val left = keys.filter { it != unwanted && parse(it).fingerprint != unwanted }
                        require(left.size < keys.size) { "No key has the fingerprint '$unwanted'." }
                        keys = left
                    }
                    change.addKey?.let(::parse)?.let { added ->
                        keys = keys.filter { parse(it).fingerprint != added.fingerprint } + added.line
                    }
                    change.port?.let { store.port = it }
                    if (keys != store.authorizedKeys) store.authorizedKeys = keys
                    change.enabled?.let { store.enabled = it }
                    apply()
                }
            }

        override fun onLogin(
            address: String,
            key: AuthorizedSshKey,
        ): AutoCloseable? {
            val use = if (mcpServerRuns) activity.begin() else null
            if (use != null) {
                val name = key.name.ifEmpty { key.fingerprint }
                serverLog.log(ServerLogEntry.Type.SHELL, AdbR.string.radio_ssh_log_login, address, name)
            }
            return use
        }

        override fun onRefused(address: String) = serverLog.logAuthFailure(address)

        /** Makes the server match the settings. Any change of them ends the sessions. */
        private suspend fun apply(): SshStatus {
            val wanted =
                if (mcpServerRuns && store.enabled && store.authorizedKeys.isNotEmpty()) {
                    Wanted(settings.getServerConfig().bindHost, store.port, store.authorizedKeys)
                } else {
                    null
                }
            if (wanted == null || wanted != running?.settings) {
                stop()
                if (wanted != null) start(wanted)
            }
            return publish()
        }

        private fun stop() {
            running?.server?.stop()
            running = null
            error = null
        }

        @Suppress("TooGenericExceptionCaught") // the library wraps what goes wrong in many ways, and all of it is shown
        private fun start(wanted: Wanted) {
            val host = wanted.host
            try {
                SshRuntime.prepare(files.home)
                val server =
                    RadioSshServer(hostKey.pair, wanted.keys.map(::parse), shells, files.home, this) {
                        runBlocking { withTimeoutOrNull(FILES_WAIT_MS) { allowFiles() } }
                    }
                try {
                    val port = server.start(host, wanted.port)
                    running = Running(server, if (':' in host) "[$host]:$port" else "$host:$port", wanted)
                } catch (e: Exception) {
                    server.stop()
                    throw e
                }
            } catch (e: Exception) {
                Log.w(TAG, "SSH did not start", e)
                error = startProblem(e, wanted.port)
                return
            }
            // Can take a while when ADB must be found first, and logins work without it.
            scope.launch { allowFiles() }
        }

        /** Also before each file transfer, as ADB may have been paired only after SSH started. */
        private suspend fun allowFiles() {
            if (files.isAllowed()) return
            files.allow()
            scope.launch { refresh() }
        }

        private fun startProblem(
            e: Exception,
            port: Int,
        ): String =
            when (e) {
                is BindException -> "SSH could not start: port $port is in use, or its address is gone."
                is GeneralSecurityException -> "SSH could not start: its host key cannot be used (${e.message})."
                else -> "SSH could not start: ${e.message ?: e.javaClass.simpleName}"
            }

        private fun parse(line: String): AuthorizedSshKey {
            SshRuntime.prepare(files.home)
            return AuthorizedSshKey.parse(line)
        }

        private fun publish(): SshStatus =
            SshStatus(
                enabled = store.enabled,
                port = store.port,
                keys = store.authorizedKeys.map(::parse),
                listeningOn = running?.address,
                hostKeyFingerprint = running?.let { hostKey.fingerprint },
                reachesFiles = files.isAllowed(),
                error = error,
            ).also { mutableStatus.value = it }

        private companion object {
            val PORTS = 1024..65535
            const val FILES_WAIT_MS = 15_000L
        }
    }
