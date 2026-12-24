package dev.burooj.cockpitradio.adb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

private const val CNXN = 0x4e584e43
private const val OPEN = 0x4e45504f
private const val OKAY = 0x59414b4f
private const val CLSE = 0x45534c43
private const val WRTE = 0x45545257
private const val SKIP_CHECKSUM = 0x01000001
private const val HEADER = 24

private const val AUTH = 0x48545541
private const val STLS = 0x534c5453
private const val STLS_VERSION = 0x01000000

/** What a [FakeAdbd] asks for before it says hello. */
internal enum class FakeAuth { NONE, SIGNATURE, TLS }

/**
 * A listener on 127.0.0.1 that speaks enough ADB for the real libadb to connect to it without any
 * key, which is also what a hostile app could do. [onOpen] answers each shell command. With
 * [FakeAuth.TLS] it switches to TLS first, as Wireless debugging does, and notes who connected.
 */
internal class FakeAdbd(
    private val auth: FakeAuth = FakeAuth.NONE,
    private val maxData: Int = 1024 * 1024,
    private val onOpen: FakeStream.(command: String) -> Unit,
) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val streams = ConcurrentHashMap<Int, FakeStream>()
    val port: Int = server.localPort
    val commands = CopyOnWriteArrayList<String>()

    /** The commands the client closed, in order. */
    val closed = LinkedBlockingQueue<String>()

    /** The public key of every TLS client, in the order they connected. */
    val clientKeys = CopyOnWriteArrayList<PublicKey>()

    /** How many tokens a client signed without TLS. */
    val signatures = AtomicInteger()

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                thread(isDaemon = true) { serve(socket) }
            }
        }
    }

    private fun serve(plain: Socket) {
        try {
            var socket = plain
            var input = DataInputStream(socket.getInputStream())
            var nextId = 1
            while (true) {
                val header = ByteArray(HEADER).also(input::readFully)
                val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val command = fields.int
                val arg0 = fields.int
                val arg1 = fields.int
                val payload = ByteArray(fields.int).also(input::readFully)
                if (command == CNXN && auth == FakeAuth.TLS) {
                    send(socket, STLS, STLS_VERSION, 0)
                } else if (command == STLS) {
                    socket = acceptTls(plain)
                    input = DataInputStream(socket.getInputStream())
                    hello(socket)
                } else if (command == CNXN && auth == FakeAuth.SIGNATURE) {
                    send(socket, AUTH, 1, 0, ByteArray(20))
                } else if (command == AUTH) {
                    signatures.incrementAndGet()
                    hello(socket)
                } else if (command == CNXN) {
                    hello(socket)
                } else if (command == OPEN) {
                    val service = String(payload).trimEnd('\u0000').removePrefix("shell,v2,raw:")
                    commands += service
                    val stream = FakeStream(socket, nextId++, arg0, service)
                    streams[stream.localId] = stream
                    thread(isDaemon = true) { runCatching { stream.onOpen(service) } }
                } else if (command == WRTE) {
                    streams[arg1]?.received?.put(payload)
                    send(socket, OKAY, arg1, arg0)
                } else if (command == OKAY) {
                    streams[arg1]?.asksForMore?.release()
                } else if (command == CLSE) {
                    streams.remove(arg1)?.let { closed += it.service }
                }
            }
        } catch (_: IOException) {
            // The client hung up.
        }
    }

    private fun hello(socket: Socket) = send(socket, CNXN, SKIP_CHECKSUM, maxData, "device::\u0000".toByteArray())

    private fun acceptTls(plain: Socket): Socket {
        val tls =
            serverTls().socketFactory.createSocket(plain, plain.inetAddress.hostAddress, plain.port, true) as SSLSocket
        tls.useClientMode = false
        tls.needClientAuth = true
        tls.startHandshake()
        clientKeys +=
            tls.session.peerCertificates
                .first()
                .publicKey
        return tls
    }

    private fun send(
        socket: Socket,
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray = ByteArray(0),
    ) {
        val packet = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        packet
            .putInt(command)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(payload.size)
        packet.putInt(payload.sumOf { it.toInt() and 0xFF }).putInt(command.inv()).put(payload)
        synchronized(socket) { socket.getOutputStream().write(packet.array()) }
    }

    inner class FakeStream(
        private val socket: Socket,
        val localId: Int,
        private val remoteId: Int,
        val service: String,
    ) {
        /** What the client wrote, one entry for each packet. */
        val received = LinkedBlockingQueue<ByteArray>()

        /** One permit for each time the client said it is ready for more. */
        val asksForMore = Semaphore(0)

        fun accept() = send(socket, OKAY, localId, remoteId)

        /** What adbd does with a service it does not offer. */
        fun refuse() = send(socket, CLSE, 0, remoteId)

        fun write(bytes: ByteArray) = send(socket, WRTE, localId, remoteId, bytes)

        fun closeStream() = send(socket, CLSE, localId, remoteId)

        /** Loses the whole connection, as when adbd restarts. */
        fun hangUp() = socket.close()

        fun finish(
            stdout: String = "",
            exit: Int = 0,
        ) {
            accept()
            write(shellPackets(stdout, exit))
            closeStream()
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }
}

private fun serverTls(): SSLContext {
    val identity = testKeyStore().loadOrCreateIdentity()
    val keys = KeyStore.getInstance("PKCS12").apply { load(null) }
    keys.setKeyEntry("server", identity.privateKey, CharArray(0), arrayOf(identity.certificate))
    val managers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }
    val acceptAnyone =
        object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    return SSLContext.getInstance("TLSv1.3").apply { init(managers.keyManagers, arrayOf(acceptAnyone), null) }
}

internal fun shellPacket(
    id: Int,
    payload: ByteArray,
): ByteArray =
    ByteBuffer
        .allocate(5 + payload.size)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(id.toByte())
        .putInt(payload.size)
        .put(payload)
        .array()

internal fun shellPackets(
    stdout: String,
    exit: Int,
): ByteArray {
    val out = ByteArrayOutputStream()
    if (stdout.isNotEmpty()) out.write(shellPacket(ShellV2Stream.ID_STDOUT, stdout.toByteArray()))
    out.write(shellPacket(ShellV2Stream.ID_EXIT, byteArrayOf(exit.toByte())))
    return out.toByteArray()
}
