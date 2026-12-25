package dev.burooj.cockpitradio.ssh

import android.util.Log
import dev.burooj.cockpitradio.adb.ShellV2Packet
import dev.burooj.cockpitradio.adb.ShellV2Stream
import kotlinx.coroutines.runBlocking
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.Signal
import org.apache.sshd.server.SignalListener
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.shell.ProcessShell
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread

private const val TAG = "RadioSsh"
private const val COPY_BYTES = 16 * 1024
private const val EXIT_FAILED = 255 // what ssh itself returns when the command could not run

/** One SSH command, or a login shell when [line] is null, joined to the shell that [shells] opens for it. */
internal class SshCommand(
    private val line: String?,
    private val shells: SshShells,
) : Command {
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private lateinit var errors: OutputStream
    private lateinit var onExit: ExitCallback

    private val lock = Any()
    private var destroyed = false
    private var runner: Thread? = null
    private var stream: ShellV2Stream? = null
    private var appShell: ProcessShell? = null
    private var resizer: ExecutorService? = null

    override fun setInputStream(stream: InputStream) {
        input = stream
    }

    override fun setOutputStream(stream: OutputStream) {
        output = stream
    }

    override fun setErrorStream(stream: OutputStream) {
        errors = stream
    }

    override fun setExitCallback(callback: ExitCallback) {
        onExit = callback
    }

    override fun start(
        channel: ChannelSession,
        env: Environment,
    ) {
        runner = thread(isDaemon = true, name = "radio-ssh") { run(channel, env) }
    }

    override fun destroy(channel: ChannelSession) {
        synchronized(lock) {
            destroyed = true
            resizer?.shutdownNow()
            stream?.let { runCatching { it.close() } }
            appShell?.destroy(channel)
        }
        runner?.interrupt()
    }

    @Suppress("TooGenericExceptionCaught") // whatever goes wrong, the client must be told that the command ended
    private fun run(
        channel: ChannelSession,
        env: Environment,
    ) {
        try {
            // The library sets a size only when the client asked for a terminal.
            val terminal = env.env[Environment.ENV_TERM]?.takeIf { Environment.ENV_COLUMNS in env.env }
            when (val shell = runBlocking { shells.open(line, terminal) }) {
                is SshShell.Adb -> onExit.onExit(runInAdb(shell.stream, env, inTerminal = terminal != null))
                is SshShell.App -> runInApp(shell, channel, env)?.let(onExit::onExit)
            }
        } catch (e: Exception) {
            if (synchronized(lock) { destroyed }) return // the client left, and that broke the streams
            Log.w(TAG, "SSH command failed", e)
            runCatching { tell(e.message ?: e.javaClass.simpleName) }
            onExit.onExit(EXIT_FAILED)
        }
    }

    private fun runInAdb(
        shell: ShellV2Stream,
        env: Environment,
        inTerminal: Boolean,
    ): Int {
        val open =
            synchronized(lock) {
                stream = shell
                !destroyed
            }
        return shell.use {
            if (!open) return@use EXIT_FAILED
            if (inTerminal) followSize(shell, env)
            thread(isDaemon = true, name = "radio-ssh-input") { copyInput(shell, inTerminal) }
            copyOutput(shell)
        }
    }

    private fun copyOutput(shell: ShellV2Stream): Int {
        while (true) {
            when (val packet = shell.read()) {
                is ShellV2Packet.StdOut -> output.writeNow(packet.payload)
                is ShellV2Packet.StdError -> errors.writeNow(packet.payload)
                is ShellV2Packet.Exit -> return packet.exitCode
            }
        }
    }

    private fun copyInput(
        shell: ShellV2Stream,
        inTerminal: Boolean,
    ) {
        try {
            val buffer = ByteArray(COPY_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                shell.writeStdin(buffer, count)
            }
            // A terminal has no end of input: there Ctrl-D is typed.
            if (!inTerminal) shell.closeStdin()
        } catch (e: IOException) {
            Log.d(TAG, "The command stopped reading its input", e)
        }
    }

    /** On a thread of its own: a write waits for the shell, and the caller is the thread that reads the network. */
    private fun followSize(
        shell: ShellV2Stream,
        env: Environment,
    ) {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "radio-ssh-size").apply { isDaemon = true } }
        synchronized(lock) {
            resizer = worker
            if (destroyed) worker.shutdownNow()
        }
        val resize = Runnable { runCatching { env.size()?.let { (rows, columns) -> shell.resize(rows, columns) } } }
        val listener =
            SignalListener { _, _ ->
                try {
                    worker.execute(resize)
                } catch (e: RejectedExecutionException) {
                    Log.d(TAG, "The window changed size after the shell ended", e)
                }
            }
        env.addSignalListener(listener, Signal.WINCH)
        listener.signal(null, Signal.WINCH)
    }

    private fun Environment.size(): Pair<Int, Int>? {
        val rows = env[Environment.ENV_LINES]?.toIntOrNull() ?: return null
        val columns = env[Environment.ENV_COLUMNS]?.toIntOrNull() ?: return null
        return rows to columns
    }

    /**
     * Returns the exit code, or null when the client has left. Input, output and errors each have a thread: the
     * library's own wrapper has one for all, and hangs when a command such as `cat` fills its output while more input
     * waits.
     */
    private fun runInApp(
        app: SshShell.App,
        channel: ChannelSession,
        env: Environment,
    ): Int? {
        tell("${app.reason} This runs as the Radio app, which may do much less.")
        if (line == null) tell("It is not a full terminal: typing is not shown and Ctrl-C does nothing. Leave with 'exit'.")
        val shell = ProcessShell(if (line == null) listOf(app.program, "-i") else listOf(app.program, "-c", line))
        shell.setSession(channel.serverSession)
        synchronized(lock) {
            if (destroyed) return null
            shell.start(channel, env)
            appShell = shell
        }
        thread(isDaemon = true, name = "radio-ssh-input") {
            try {
                shell.inputStream.use { input.copyNow(it) }
            } catch (e: IOException) {
                Log.d(TAG, "The command stopped reading its input", e)
            }
        }
        val errorsDone =
            thread(isDaemon = true, name = "radio-ssh-errors") { runCatching { shell.errorStream.copyNow(errors) } }
        shell.outputStream.copyNow(output)
        errorsDone.join()
        return shell.exitValue()
    }

    private fun InputStream.copyNow(to: OutputStream) {
        val buffer = ByteArray(COPY_BYTES)
        while (true) {
            val count = read(buffer)
            if (count < 0) return
            to.write(buffer, 0, count)
            to.flush()
        }
    }

    private fun tell(message: String) = errors.writeNow("Radio: $message\r\n".toByteArray())

    private fun OutputStream.writeNow(bytes: ByteArray) {
        write(bytes)
        flush()
    }
}
