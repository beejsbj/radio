package dev.burooj.cockpitradio.termux

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class InMemoryTermuxKeyStore : TermuxKeyStore {
    @Volatile
    var privateKey: ByteArray? = null

    @Volatile
    var publicKey: String? = null

    val pinnedHostKeys = mutableMapOf<String, TermuxPinnedHostKey>()

    override fun loadPrivateKeyOpenSsh(): ByteArray? = privateKey?.copyOf()

    override fun loadPublicKeyOpenSsh(): String? = publicKey

    override fun saveKeyPair(
        privateKeyOpenSsh: ByteArray,
        publicKeyOpenSsh: String,
    ) {
        privateKey = privateKeyOpenSsh.copyOf()
        publicKey = publicKeyOpenSsh
    }

    override fun loadPinnedHostKey(hostId: String): TermuxPinnedHostKey? = pinnedHostKeys[hostId]

    override fun savePinnedHostKey(
        hostId: String,
        key: TermuxPinnedHostKey,
    ) {
        pinnedHostKeys[hostId] = key
    }
}

class FakeRunCommandLauncher(
    var setupStatus: TermuxSetupStatus =
        TermuxSetupStatus(
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            appPackageName = "dev.burooj.cockpitradio",
        ),
    var onRun: (String) -> TermuxRunCommandResult = { TermuxRunCommandResult.Dispatched },
) : TermuxRunCommandLauncher {
    val scripts = CopyOnWriteArrayList<String>()

    override fun status(): TermuxSetupStatus = setupStatus

    override fun runCommand(script: String): TermuxRunCommandResult {
        scripts += script
        return onRun(script)
    }
}

/**
 * In-process Apache MINA SSHD server executing commands via `/bin/sh -c` and serving SFTP
 * rooted in [rootDir], for deterministic JVM unit tests without needing a phone or container.
 */
class TermuxTestServer(
    val rootDir: Path = Files.createTempDirectory("termux-test-"),
    hostKeyFile: Path? = null,
    private val fixedPort: Int = 0,
) {
    private val authorizedKeys = CopyOnWriteArrayList<String>()
    private val sshd: SshServer = SshServer.setUpDefaultServer()
    val hostKeyPath: Path = hostKeyFile ?: rootDir.resolve("host_key.ser")

    @Volatile
    var acceptAllKeys: Boolean = false

    val port: Int
        get() = sshd.port

    val isRunning: Boolean
        get() = sshd.isStarted

    init {
        sshd.host = "127.0.0.1"
        sshd.port = fixedPort
        sshd.keyPairProvider =
            if (hostKeyFile != null && Files.exists(hostKeyFile)) {
                SimpleGeneratorHostKeyProvider(hostKeyFile)
            } else {
                generateFreshHostKeyProvider()
            }
        sshd.publickeyAuthenticator = { _, key, _ ->
            if (acceptAllKeys) {
                true
            } else {
                authorizedKeys.any { line ->
                    runCatching {
                        val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(line)
                        val resolved = entry.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING)
                        resolved == key
                    }.getOrDefault(false)
                }
            }
        }
        sshd.setCommandFactory { _, command -> ShellExecCommand(command, rootDir.toFile()) }
        sshd.subsystemFactories =
            listOf(
                SftpSubsystemFactory
                    .Builder()
                    .build(),
            )
        // Point SFTP default dir at our temp directory (not real user home).
        sshd.fileSystemFactory = VirtualFileSystemFactory(rootDir)
    }

    fun start() {
        if (!sshd.isStarted) {
            sshd.start()
        }
    }

    fun stop() {
        if (sshd.isStarted) {
            sshd.stop(true)
        }
    }

    fun authorizeKey(openSshPublicKey: String) {
        authorizedKeys += openSshPublicKey.trim()
    }

    fun clearAuthorizedKeys() {
        authorizedKeys.clear()
    }

    fun useNewHostKey() {
        sshd.keyPairProvider = generateFreshHostKeyProvider()
    }

    private fun generateFreshHostKeyProvider(): KeyPairProvider {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(256)
        val kp = gen.generateKeyPair()
        return KeyPairProvider { _ -> listOf(kp) }
    }

    private class ShellExecCommand(
        private val command: String,
        private val workDir: File,
    ) : Command {
        private var out: OutputStream? = null
        private var err: OutputStream? = null
        private var exitCallback: ExitCallback? = null
        private val processRef = AtomicReference<Process?>(null)
        private val destroyed = AtomicBoolean(false)
        private var worker: Thread? = null

        override fun setInputStream(input: InputStream?) = Unit

        override fun setOutputStream(output: OutputStream?) {
            out = output
        }

        override fun setErrorStream(error: OutputStream?) {
            err = error
        }

        override fun setExitCallback(callback: ExitCallback?) {
            exitCallback = callback
        }

        override fun start(
            channel: ChannelSession?,
            env: Environment?,
        ) {
            val pb = ProcessBuilder("/bin/sh", "-c", command).directory(workDir)
            pb.environment()["HOME"] = workDir.absolutePath
            pb.environment()["TMPDIR"] = workDir.absolutePath
            val process = pb.start()
            processRef.set(process)
            worker =
                Thread({
                    val outThread = Thread { copyQuietly(process.inputStream, out) }.apply { start() }
                    val errThread = Thread { copyQuietly(process.errorStream, err) }.apply { start() }
                    val code =
                        try {
                            process.waitFor()
                        } catch (_: InterruptedException) {
                            process.destroyForcibly()
                            137
                        }
                    outThread.join(1_000)
                    errThread.join(1_000)
                    exitCallback?.onExit(code)
                }, "test-ssh-cmd").apply {
                    isDaemon = true
                    start()
                }
        }

        override fun destroy(channel: ChannelSession?) {
            if (destroyed.compareAndSet(false, true)) {
                processRef.get()?.let { proc ->
                    proc.destroy()
                    if (!proc.waitFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }
                worker?.interrupt()
            }
        }

        private fun copyQuietly(
            input: InputStream,
            output: OutputStream?,
        ) {
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0 && output != null) {
                        output.write(buf, 0, n)
                        output.flush()
                    }
                }
            } catch (_: Exception) {
                ByteArrayOutputStream()
            }
        }
    }
}
