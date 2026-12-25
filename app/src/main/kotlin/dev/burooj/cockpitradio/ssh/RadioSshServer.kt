package dev.burooj.cockpitradio.ssh

import android.util.Log
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.file.nativefs.NativeFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.shell.ShellFactory
import org.apache.sshd.sftp.server.SftpSubsystem
import org.apache.sshd.sftp.server.SftpSubsystemConfigurator
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.FileSystem
import java.security.KeyPair
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RadioSsh"

/** Hears about logins. [onLogin] returns what to close when the session ends, or null to turn the client away. */
interface SshSessionObserver {
    fun onLogin(
        address: String,
        key: AuthorizedSshKey,
    ): AutoCloseable?

    fun onRefused(address: String)
}

/** The SSH server: login by key only, commands and logins through [shells], files as the app. */
class RadioSshServer(
    private val hostKey: KeyPair,
    private val authorizedKeys: List<AuthorizedSshKey>,
    private val shells: SshShells,
    private val home: File,
    private val observer: SshSessionObserver,
    /** Called before each file transfer. It may block. */
    private val beforeFiles: () -> Unit = {},
) {
    private val sessions = Collections.newSetFromMap(ConcurrentHashMap<AutoCloseable, Boolean>())
    private val server: SshServer = SshServer.setUpDefaultServer()

    /** Starts listening and returns the port. Throws an [java.io.IOException] when the address cannot be used. */
    fun start(
        host: String,
        port: Int,
    ): Int {
        server.host = host
        server.port = port
        server.keyPairProvider = KeyPairProvider.wrap(hostKey)
        server.userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
        server.publickeyAuthenticator =
            PublickeyAuthenticator { _, key, session ->
                val known = authorizedKeys.firstOrNull { KeyUtils.compareKeys(it.key, key) }
                // The client has not proved yet that it holds the key: only the library's own event says that.
                session.setAttribute(OFFERED_KEY, known ?: NO_KEY)
                known != null
            }
        server.forwardingFilter = RejectAllForwardingFilter.INSTANCE
        server.shellFactory = ShellFactory { SshCommand(null, shells) }
        server.commandFactory = CommandFactory { _, line -> SshCommand(line, shells) }
        server.fileSystemFactory = NativeFileSystemFactory()
        server.subsystemFactories = listOf(HomeSftpFactory(home, beforeFiles))
        server.addSessionListener(SessionWatch())
        // As in other SSH servers: a quiet login stays, and a client that has gone is noticed by TCP.
        CoreModuleProperties.IDLE_TIMEOUT.set(server, Duration.ZERO)
        CoreModuleProperties.SOCKET_KEEPALIVE.set(server, true)
        // A command whose output nobody reads yet, as in `ssh phone logcat | less`, waits instead of failing.
        CoreModuleProperties.WAIT_FOR_SPACE_TIMEOUT.set(server, Duration.ofDays(1))
        server.start()
        return server.port
    }

    /** Lets go at once of what [SshSessionObserver.onLogin] returned; the sessions end with [stop]. */
    fun release() {
        sessions.toList().forEach(::release)
    }

    fun stop() {
        release()
        server.stop(true)
    }

    private fun release(session: AutoCloseable) {
        if (sessions.remove(session)) session.close()
    }

    private inner class SessionWatch : SessionListener {
        override fun sessionEvent(
            session: Session,
            event: SessionListener.Event,
        ) {
            if (event != SessionListener.Event.Authenticated) return
            val key = session.getAttribute(OFFERED_KEY) as? AuthorizedSshKey
            val use = key?.let { observer.onLogin(session.address(), it) }
            if (use == null) {
                session.close(true)
            } else {
                sessions.add(use)
                session.setAttribute(USE, use)
                if (!session.isOpen) release(use)
            }
        }

        override fun sessionClosed(session: Session) {
            val use = session.getAttribute(USE)
            if (use != null) {
                release(use)
            } else if (session.getAttribute(OFFERED_KEY) === NO_KEY) {
                observer.onRefused(session.address())
            }
        }

        private fun Session.address(): String =
            (ioSession?.remoteAddress as? InetSocketAddress)?.address?.hostAddress ?: "an unknown address"
    }

    private companion object {
        val NO_KEY = Any()
        val OFFERED_KEY = AttributeRepository.AttributeKey<Any>()
        val USE = AttributeRepository.AttributeKey<AutoCloseable>()
    }
}

/** File transfer for `scp` and `sftp` that starts in [home]; the library would start in `/`. */
private class HomeSftpFactory(
    private val home: File,
    private val beforeFiles: () -> Unit,
) : SftpSubsystemFactory() {
    override fun createSubsystem(channel: ChannelSession): Command = HomeSftp(channel, this, home, beforeFiles)

    private class HomeSftp(
        channel: ChannelSession,
        configurator: SftpSubsystemConfigurator,
        private val home: File,
        private val beforeFiles: () -> Unit,
    ) : SftpSubsystem(channel, configurator) {
        /** On a thread of its own, unlike the rest of the setup. */
        override fun run() {
            runCatching(beforeFiles).onFailure { Log.w(TAG, "Could not prepare the files", it) }
            super.run()
        }

        override fun setFileSystem(fileSystem: FileSystem) {
            super.setFileSystem(fileSystem)
            defaultDir = home.toPath()
        }
    }
}
