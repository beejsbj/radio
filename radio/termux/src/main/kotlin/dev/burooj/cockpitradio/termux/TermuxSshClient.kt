package dev.burooj.cockpitradio.termux

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val KEY_COMMENT = "radio-termux"
private const val IDENTITY_NAME = "radio-termux"
private const val READ_CHUNK_BYTES = 8192
private const val KILL_CHANNEL_TIMEOUT_MS = 3_000
private const val EOF_POLL_MS = 15L
private const val SFTP_SSH_FX_NO_SUCH_FILE = 2
private const val SFTP_DEFAULT_MODE_MASK = "0777"
private const val OCTAL_RADIX = 8
private const val DEFAULT_HOST_KEY_ORDER =
    "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256"

/**
 * Result of running a command to completion (or cancellation) over SSH.
 */
data class TermuxExecOutcome(
    val exitCode: Int?,
    val killed: Boolean,
    val failure: String? = null,
)

/**
 * Live handle for an SSH command execution whose output streams into a [TermuxOutputBuffer].
 */
interface TermuxSshBackend {
    suspend fun executeStreaming(
        request: TermuxExecRequest,
        buffer: TermuxOutputBuffer,
        onOutputAppended: () -> Unit,
        killSignal: AtomicBoolean,
        onHandleReady: (suspend () -> Unit) -> Unit,
    ): TermuxExecOutcome

    suspend fun readFile(
        path: String,
        offsetBytes: Long,
        maxBytes: Int,
    ): TermuxFileReadResult

    suspend fun writeFile(
        path: String,
        content: String,
        append: Boolean,
        createParents: Boolean,
        modeOctal: String? = null,
    ): TermuxFileWriteResult

    fun close()
}

/**
 * Real SSH client backed by `com.github.mwiede:jsch` + Bouncy Castle.
 *
 * - Tries loopback addresses first, then the phone's own current addresses.
 * - Pins the SSH host key on first connect (TOFU) under a logical host id and refuses changed keys.
 * - Generates its own Ed25519 key pair on first use and stores it via [TermuxKeyStore] (encrypted
 *   with Android Keystore on device). Never logs or returns private key material.
 * - When `sshd` is unreachable or rejects the key, dispatches Termux's `RUN_COMMAND` intent once
 *   to start `sshd` or append the public key to `~/.ssh/authorized_keys`, then retries.
 * - Cancelling stops the remote process group via a pidfile kill command on the same session,
 *   not just by dropping the socket.
 */
class TermuxSshClient(
    private val keyStore: TermuxKeyStore,
    private val addressProvider: TermuxAddressProvider,
    private val launcher: TermuxRunCommandLauncher,
    private val config: TermuxConfig = TermuxConfig(),
) : TermuxSshBackend {
    private val sessionMutex = Mutex()
    private val keyMutex = Mutex()

    @Volatile
    private var activeSession: Session? = null

    @Volatile
    private var activeHost: String? = null

    override suspend fun executeStreaming(
        request: TermuxExecRequest,
        buffer: TermuxOutputBuffer,
        onOutputAppended: () -> Unit,
        killSignal: AtomicBoolean,
        onHandleReady: (suspend () -> Unit) -> Unit,
    ): TermuxExecOutcome =
        withContext(Dispatchers.IO) {
            val session = ensureConnectedSession()
            val token =
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(16)
            val remoteCommand = TermuxRemoteScript.buildExecCommand(request, token, config.useSetsid)
            val channel =
                try {
                    session.openChannel("exec") as ChannelExec
                } catch (e: JSchException) {
                    // Session might have gone stale between calls; reconnect once and retry.
                    invalidateSession(session)
                    val refreshed = ensureConnectedSession()
                    refreshed.openChannel("exec") as ChannelExec
                }
            if (killSignal.get()) {
                // Stopped while still connecting: never start the command.
                runCatching { channel.disconnect() }
                return@withContext TermuxExecOutcome(exitCode = null, killed = true)
            }
            val boundSession = channel.session
            val closed = AtomicBoolean(false)

            val killer: suspend () -> Unit = {
                killSignal.set(true)
                runKillSequence(boundSession, channel, token, closed)
            }
            onHandleReady(killer)

            try {
                channel.setInputStream(null)
                val stdout = channel.inputStream
                val stderr = channel.errStream
                channel.setCommand(remoteCommand)
                channel.connect(config.connectTimeoutMs)

                if (killSignal.get()) {
                    runKillSequence(boundSession, channel, token, closed)
                    return@withContext TermuxExecOutcome(exitCode = null, killed = true)
                }

                coroutineScope {
                    val outJob = launch(Dispatchers.IO) { pumpStream(stdout, buffer, onOutputAppended) }
                    val errJob = launch(Dispatchers.IO) { pumpStream(stderr, buffer, onOutputAppended) }
                    try {
                        while (!channel.isClosed && isActive && !killSignal.get()) {
                            delay(EOF_POLL_MS)
                        }
                    } finally {
                        // Kill remote process group and disconnect channel BEFORE waiting on blocked
                        // InputStream.read() jobs, so cancellation of delay() never hangs on quiet commands.
                        if (killSignal.get() || !isActive) {
                            withContext(NonCancellable) {
                                runKillSequence(boundSession, channel, token, closed)
                            }
                        }
                        outJob.join()
                        errJob.join()
                    }
                }

                if (killSignal.get()) {
                    TermuxExecOutcome(exitCode = null, killed = true)
                } else {
                    val exit = channel.exitStatus
                    if (exit >= 0) {
                        TermuxExecOutcome(exitCode = exit, killed = false)
                    } else {
                        TermuxExecOutcome(
                            exitCode = null,
                            killed = false,
                            failure = "SSH command closed without reporting an exit status",
                        )
                    }
                }
            } catch (e: CancellationException) {
                killSignal.set(true)
                runKillSequence(boundSession, channel, token, closed)
                throw e
            } catch (e: Exception) {
                if (killSignal.get()) {
                    TermuxExecOutcome(exitCode = null, killed = true)
                } else {
                    TermuxExecOutcome(exitCode = null, killed = false, failure = e.message ?: e::class.simpleName)
                }
            } finally {
                closed.set(true)
                runCatching { channel.disconnect() }
            }
        }

    override suspend fun readFile(
        path: String,
        offsetBytes: Long,
        maxBytes: Int,
    ): TermuxFileReadResult =
        withContext(Dispatchers.IO) {
            require(offsetBytes >= 0) { "offsetBytes must be >= 0" }
            require(maxBytes > 0) { "maxBytes must be > 0" }
            withSftp { sftp ->
                val resolved = resolveRemotePath(sftp, path)
                val attrs =
                    try {
                        sftp.stat(resolved)
                    } catch (e: SftpException) {
                        throw TermuxException("Cannot stat '$resolved': ${e.message}", e)
                    }
                val total = attrs.size
                if (offsetBytes >= total) {
                    return@withSftp TermuxFileReadResult(
                        path = resolved,
                        content = "",
                        offsetBytes = offsetBytes,
                        nextOffsetBytes = offsetBytes,
                        totalBytes = total,
                        hasMore = false,
                    )
                }
                val toRead = minOf(maxBytes.toLong(), total - offsetBytes).toInt()
                val raw = ByteArray(toRead)
                var readTotal = 0
                val stream = sftp.get(resolved, null, offsetBytes)
                stream.use { input ->
                    while (readTotal < toRead) {
                        val n = input.read(raw, readTotal, toRead - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                }
                val slice = if (readTotal == raw.size) raw else raw.copyOf(readTotal)
                val endOffset = offsetBytes + slice.size
                val hasMoreRaw = endOffset < total
                val safeLen = if (hasMoreRaw) completeUtf8PrefixLength(slice) else slice.size
                if (hasMoreRaw && safeLen == 0) {
                    throw TermuxException(
                        "maxBytes ($maxBytes) is too small to read the next UTF-8 character at offset $offsetBytes",
                    )
                }
                val nextOffset = offsetBytes + safeLen
                TermuxFileReadResult(
                    path = resolved,
                    content = String(slice, 0, safeLen, Charsets.UTF_8),
                    offsetBytes = offsetBytes,
                    nextOffsetBytes = nextOffset,
                    totalBytes = total,
                    hasMore = nextOffset < total,
                )
            }
        }

    override suspend fun writeFile(
        path: String,
        content: String,
        append: Boolean,
        createParents: Boolean,
        modeOctal: String?,
    ): TermuxFileWriteResult =
        withContext(Dispatchers.IO) {
            val bytes = content.toByteArray(Charsets.UTF_8)
            val parsedMode = modeOctal?.let { parseOctalMode(it) }
            withSftp { sftp ->
                val resolved = resolveRemotePath(sftp, path)
                if (createParents) {
                    ensureParentDirs(sftp, resolved)
                }
                if (append) {
                    ByteArrayInputStream(bytes).use { input ->
                        sftp.put(input, resolved, ChannelSftp.APPEND)
                    }
                } else {
                    val tempPath = "$resolved.radio-tmp-${UUID.randomUUID().toString().take(8)}"
                    try {
                        ByteArrayInputStream(bytes).use { input ->
                            sftp.put(input, tempPath, ChannelSftp.OVERWRITE)
                        }
                        if (parsedMode != null) {
                            sftp.chmod(parsedMode, tempPath)
                        }
                        replaceFileAtomically(sftp, tempPath, resolved)
                    } catch (e: Exception) {
                        runCatching { sftp.rm(tempPath) }
                        throw e
                    }
                }
                if (append && parsedMode != null) {
                    sftp.chmod(parsedMode, resolved)
                }
                TermuxFileWriteResult(
                    path = resolved,
                    bytesWritten = bytes.size.toLong(),
                    appended = append,
                )
            }
        }

    override fun close() {
        val session = activeSession
        activeSession = null
        activeHost = null
        runCatching { session?.disconnect() }
    }

    private suspend fun <T> withSftp(block: (ChannelSftp) -> T): T {
        val session = ensureConnectedSession()
        val channel =
            try {
                session.openChannel("sftp") as ChannelSftp
            } catch (e: JSchException) {
                invalidateSession(session)
                val refreshed = ensureConnectedSession()
                refreshed.openChannel("sftp") as ChannelSftp
            }
        return try {
            channel.connect(config.connectTimeoutMs)
            block(channel)
        } catch (e: TermuxException) {
            throw e
        } catch (e: SftpException) {
            throw TermuxException("SFTP error: ${e.message}", e)
        } finally {
            runCatching { channel.disconnect() }
        }
    }

    private suspend fun ensureConnectedSession(): Session =
        sessionMutex.withLock {
            val existing = activeSession
            if (existing != null && existing.isConnected) return@withLock existing
            activeSession = null
            activeHost = null
            val fresh = connectWithBootstrap()
            activeSession = fresh.first
            activeHost = fresh.second
            fresh.first
        }

    private fun invalidateSession(stale: Session) {
        if (activeSession === stale) {
            activeSession = null
            activeHost = null
        }
        runCatching { stale.disconnect() }
    }

    private suspend fun connectWithBootstrap(): Pair<Session, String> {
        val (privateKey, publicKey) = loadOrCreateKeyPair()
        try {
            val first = tryConnectCandidates(privateKey, publicKey)
            if (first is ConnectAttempt.Connected) return first.session to first.host
            if (first is ConnectAttempt.HostKeyMismatch) throw first.error

            val setupStatus = launcher.status()
            if (first is ConnectAttempt.Unreachable) {
                if (!setupStatus.termuxInstalled || !setupStatus.runCommandPermissionGranted) {
                    throw TermuxSetupException(
                        TermuxDiagnostics.sshdUnreachable(config.port, first.attemptedHosts, setupStatus),
                    )
                }
                val launch = launcher.runCommand(TermuxRemoteScript.buildStartSshdScript(config.port))
                if (launch is TermuxRunCommandResult.Failed) {
                    throw TermuxSetupException(
                        TermuxDiagnostics.sshdUnreachable(
                            config.port,
                            first.attemptedHosts,
                            setupStatus,
                            launch.reason,
                        ),
                    )
                }
                val retried = pollUntilReachable(privateKey, publicKey, config.sshdStartPollTimeoutMs)
                if (retried is ConnectAttempt.Connected) return retried.session to retried.host
                if (retried is ConnectAttempt.HostKeyMismatch) throw retried.error
                if (retried is ConnectAttempt.Unreachable) {
                    throw TermuxSetupException(
                        TermuxDiagnostics.sshdUnreachable(config.port, retried.attemptedHosts, setupStatus),
                    )
                }
                // Reached sshd after starting it, now auth failed -> fall through to authorized_keys bootstrap.
            }

            // Auth failed against a reachable sshd whose host key matched.
            if (!setupStatus.termuxInstalled || !setupStatus.runCommandPermissionGranted) {
                throw TermuxSetupException(TermuxDiagnostics.authRejected(publicKey, setupStatus))
            }
            val addKey = launcher.runCommand(TermuxRemoteScript.buildAddAuthorizedKeyScript(publicKey))
            if (addKey is TermuxRunCommandResult.Failed) {
                throw TermuxSetupException(TermuxDiagnostics.authRejected(publicKey, setupStatus, addKey.reason))
            }
            val retriedAuth = pollUntilConnected(privateKey, publicKey, config.authRetryPollTimeoutMs)
            when (retriedAuth) {
                is ConnectAttempt.Connected -> {
                    return retriedAuth.session to retriedAuth.host
                }

                is ConnectAttempt.HostKeyMismatch -> {
                    throw retriedAuth.error
                }

                is ConnectAttempt.AuthRejected -> {
                    throw TermuxSetupException(TermuxDiagnostics.authRejected(publicKey, setupStatus))
                }

                is ConnectAttempt.Unreachable -> {
                    throw TermuxSetupException(
                        TermuxDiagnostics.sshdUnreachable(config.port, retriedAuth.attemptedHosts, setupStatus),
                    )
                }
            }
        } finally {
            privateKey.fill(0)
        }
    }

    private suspend fun pollUntilReachable(
        privateKey: ByteArray,
        publicKey: String,
        timeoutMs: Long,
    ): ConnectAttempt {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: ConnectAttempt = ConnectAttempt.Unreachable(emptyList())
        while (System.currentTimeMillis() < deadline) {
            delay(config.pollIntervalMs)
            last = tryConnectCandidates(privateKey, publicKey)
            if (last !is ConnectAttempt.Unreachable) return last
        }
        return last
    }

    private suspend fun pollUntilConnected(
        privateKey: ByteArray,
        publicKey: String,
        timeoutMs: Long,
    ): ConnectAttempt {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: ConnectAttempt = ConnectAttempt.AuthRejected
        while (System.currentTimeMillis() < deadline) {
            delay(config.pollIntervalMs)
            last = tryConnectCandidates(privateKey, publicKey)
            if (last is ConnectAttempt.Connected || last is ConnectAttempt.HostKeyMismatch) return last
        }
        return last
    }

    private fun tryConnectCandidates(
        privateKey: ByteArray,
        publicKey: String,
    ): ConnectAttempt {
        val hosts = addressProvider.candidateHosts().distinct()
        if (hosts.isEmpty()) return ConnectAttempt.Unreachable(emptyList())
        val attempted = mutableListOf<String>()
        var sawAuthRejected = false
        for (host in hosts) {
            attempted += host
            when (val result = tryConnectSingle(host, privateKey, publicKey)) {
                is ConnectAttempt.Connected -> return result
                is ConnectAttempt.HostKeyMismatch -> return result
                is ConnectAttempt.AuthRejected -> sawAuthRejected = true
                is ConnectAttempt.Unreachable -> Unit
            }
        }
        return if (sawAuthRejected) ConnectAttempt.AuthRejected else ConnectAttempt.Unreachable(attempted)
    }

    private fun tryConnectSingle(
        host: String,
        privateKey: ByteArray,
        publicKey: String,
    ): ConnectAttempt {
        val hostId = TermuxHostKeyRepository.logicalHostId(config.port)
        val hostKeyRepo = TermuxHostKeyRepository(keyStore, hostId)
        val jsch = JSch()
        jsch.hostKeyRepository = hostKeyRepo
        val pubBytes = publicKey.toByteArray(Charsets.UTF_8)
        jsch.addIdentity(IDENTITY_NAME, privateKey.copyOf(), pubBytes, null)
        val session = jsch.getSession(config.username, host, config.port)
        val pinned = keyStore.loadPinnedHostKey(hostId)
        session.setConfig("server_host_key", hostKeyOrder(pinned?.type))
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("HashKnownHosts", "no")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("PubkeyAcceptedAlgorithms", "ssh-ed25519,ecdsa-sha2-nistp256,rsa-sha2-512,rsa-sha2-256")
        return try {
            session.connect(config.connectTimeoutMs)
            ConnectAttempt.Connected(session, host)
        } catch (e: JSchException) {
            runCatching { session.disconnect() }
            hostKeyRepo.lastMismatch?.let { return ConnectAttempt.HostKeyMismatch(it) }
            val msg = e.message.orEmpty()
            when {
                msg.contains("Auth fail", ignoreCase = true) ||
                    msg.contains("Auth cancel", ignoreCase = true) ||
                    msg.contains("USERAUTH fail", ignoreCase = true) -> {
                    ConnectAttempt.AuthRejected
                }

                isConnectivityError(e) -> {
                    ConnectAttempt.Unreachable(listOf(host))
                }

                msg.contains("HostKey has been changed", ignoreCase = true) -> {
                    ConnectAttempt.HostKeyMismatch(
                        TermuxHostKeyMismatchException(
                            hostId = hostId,
                            pinnedFingerprint = pinned?.fingerprintSha256 ?: "unknown",
                            presentedFingerprint = "unknown",
                            message = msg,
                        ),
                    )
                }

                else -> {
                    ConnectAttempt.Unreachable(listOf(host))
                }
            }
        }
    }

    private fun isConnectivityError(e: JSchException): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is ConnectException || cur is SocketTimeoutException || cur is NoRouteToHostException) {
                return true
            }
            cur = cur.cause
        }
        val msg = e.message.orEmpty()
        return msg.contains("Connection refused", ignoreCase = true) ||
            msg.contains("timeout", ignoreCase = true) ||
            msg.contains("ECONNREFUSED", ignoreCase = true) ||
            msg.contains("ENETUNREACH", ignoreCase = true)
    }

    private suspend fun loadOrCreateKeyPair(): Pair<ByteArray, String> =
        keyMutex.withLock {
            val existingPriv = keyStore.loadPrivateKeyOpenSsh()
            val existingPub = keyStore.loadPublicKeyOpenSsh()
            if (existingPriv != null && !existingPub.isNullOrBlank()) {
                return@withLock existingPriv to existingPub
            }
            val (privBytes, pubStr) = TermuxEd25519KeyGenerator.generate(KEY_COMMENT)
            keyStore.saveKeyPair(privBytes, pubStr)
            privBytes to pubStr
        }

    private fun runKillSequence(
        session: Session,
        channel: ChannelExec,
        token: String,
        closed: AtomicBoolean,
    ) {
        if (closed.get()) return
        // 1. Best-effort SSH signal request (supported by some servers).
        runCatching { channel.sendSignal("TERM") }
        // 2. Kill the recorded process group over a fresh exec channel on the same session so
        //    children and servers that ignore SSH signal requests are still stopped.
        if (session.isConnected) {
            var killChannel: ChannelExec? = null
            try {
                killChannel = session.openChannel("exec") as ChannelExec
                killChannel.setInputStream(null)
                killChannel.setCommand(TermuxRemoteScript.buildKillCommand(token))
                killChannel.connect(KILL_CHANNEL_TIMEOUT_MS)
                val deadline = System.currentTimeMillis() + KILL_CHANNEL_TIMEOUT_MS
                while (!killChannel.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(EOF_POLL_MS)
                }
            } catch (_: Exception) {
                // Best effort; closing the exec channel below still tears it down.
            } finally {
                runCatching { killChannel?.disconnect() }
            }
        }
        // 3. Disconnect the exec channel itself. Later calls have nothing left to stop.
        runCatching { channel.disconnect() }
        closed.set(true)
    }

    private fun pumpStream(
        input: InputStream,
        buffer: TermuxOutputBuffer,
        onOutputAppended: () -> Unit,
    ) {
        val chunk = ByteArray(READ_CHUNK_BYTES)
        try {
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n > 0) {
                    buffer.append(chunk, 0, n)
                    onOutputAppended()
                }
            }
        } catch (_: Exception) {
            // Stream closed on disconnect/kill.
        }
    }

    private fun resolveRemotePath(
        sftp: ChannelSftp,
        rawPath: String,
    ): String {
        val trimmed = rawPath.trim()
        require(trimmed.isNotEmpty() && !TermuxRemoteScript.hasNul(trimmed)) {
            "Path must be non-empty and contain no NUL characters"
        }
        return when {
            trimmed == "~" -> sftp.home
            trimmed.startsWith("~/") -> "${sftp.home.trimEnd('/')}/${trimmed.removePrefix("~/")}"
            trimmed.startsWith("/") -> trimmed
            else -> "${sftp.home.trimEnd('/')}/$trimmed"
        }
    }

    private fun ensureParentDirs(
        sftp: ChannelSftp,
        absolutePath: String,
    ) {
        val lastSlash = absolutePath.lastIndexOf('/')
        if (lastSlash <= 0) return
        val parent = absolutePath.substring(0, lastSlash)
        val parts = parent.split('/').filter { it.isNotEmpty() }
        var current = ""
        for (part in parts) {
            current += "/$part"
            if (!exists(sftp, current)) {
                try {
                    sftp.mkdir(current)
                } catch (e: SftpException) {
                    if (!exists(sftp, current)) throw e
                }
            }
        }
    }

    private fun exists(
        sftp: ChannelSftp,
        path: String,
    ): Boolean =
        try {
            val attrs: SftpATTRS = sftp.stat(path)
            attrs.isDir || attrs.isReg || attrs.isLink
        } catch (e: SftpException) {
            if (e.id == SFTP_SSH_FX_NO_SUCH_FILE) false else throw e
        }

    private fun replaceFileAtomically(
        sftp: ChannelSftp,
        tempPath: String,
        targetPath: String,
    ) {
        // Never delete the existing target file on rename failure — propagate the error intact.
        sftp.rename(tempPath, targetPath)
    }

    private fun parseOctalMode(mode: String): Int {
        val cleaned = mode.trim()
        require(cleaned.matches(Regex("^0?[0-7]{3,4}$"))) {
            "Invalid octal mode '$mode' (expected e.g. '0644' or '755')"
        }
        return cleaned.toInt(OCTAL_RADIX) and SFTP_DEFAULT_MODE_MASK.toInt(OCTAL_RADIX)
    }

    private fun hostKeyOrder(pinnedType: String?): String =
        when (pinnedType) {
            null -> DEFAULT_HOST_KEY_ORDER
            "ssh-rsa" -> "rsa-sha2-512,rsa-sha2-256,ssh-rsa,$DEFAULT_HOST_KEY_ORDER"
            else -> "$pinnedType,$DEFAULT_HOST_KEY_ORDER"
        }

    private sealed interface ConnectAttempt {
        data class Connected(
            val session: Session,
            val host: String,
        ) : ConnectAttempt

        data class HostKeyMismatch(
            val error: TermuxHostKeyMismatchException,
        ) : ConnectAttempt

        data object AuthRejected : ConnectAttempt

        data class Unreachable(
            val attemptedHosts: List<String>,
        ) : ConnectAttempt
    }
}
