package io.github.kimlca.intercomunlock.mobile.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * A small ADB client for Wireless debugging: connects over TLS, runs shell
 * commands and installs an APK. One stream at a time, blocking; call from a
 * background thread.
 *
 * Protocol: AOSP `packages/modules/adb/protocol.txt` (messages, streams) and
 * the TLS upgrade of Android 11 (CNXN, STLS, TLS 1.3 with the paired key).
 */
internal class AdbClient private constructor(
    private val input: DataInputStream,
    private val output: OutputStream,
    private val closeable: Closeable,
    /** Largest payload the device accepts per message. */
    val maxData: Int,
    /** The device's identity string, e.g. `device::ro.product.model=SM-L715F;…`. */
    val banner: String,
) : Closeable, AdbShell {

    /** The watch does not know this phone's key: pair first. */
    class NotPairedException(cause: Throwable? = null) :
        IOException("Die Uhr kennt dieses Handy noch nicht – bitte koppeln", cause)

    private var nextLocalId = 1

    /** Model from the banner, if the device sent it. */
    val model: String? get() = bannerProperty("ro.product.model")

    fun bannerProperty(name: String): String? =
        banner.substringAfter("::", "").split(';')
            .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotBlank() }

    /** Runs `shell:<command>` and returns its output (stdout and stderr). */
    override fun shell(command: String): String {
        val stream = open("shell:$command")
        return String(stream.readToEnd(), Charsets.UTF_8)
    }

    /**
     * Streams an APK to `cmd package install` (the same as `adb install`).
     * Returns the installer's answer, normally "Success".
     */
    fun install(apk: InputStream, size: Long, onProgress: (Long) -> Unit = {}): String {
        val stream = open("exec:cmd package install -S $size")
        val buffer = ByteArray(maxData)
        var sent = 0L
        while (sent < size) {
            val read = apk.read(buffer, 0, minOf(buffer.size.toLong(), size - sent).toInt())
            if (read < 0) throw IOException("APK kürzer als angegeben")
            stream.write(buffer.copyOf(read))
            sent += read
            onProgress(sent)
        }
        return String(stream.readToEnd(), Charsets.UTF_8).trim()
    }

    override fun close() {
        runCatching { closeable.close() }
    }

    // ------------------------------------------------------------------ streams

    private inner class Stream(val localId: Int, val remoteId: Int) {
        private val received = ByteArrayOutputStream()
        private var closed = false

        /** Sends [data] in messages of at most [maxData] bytes, each acknowledged by OKAY. */
        fun write(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + maxData, data.size)
                send(A_WRTE, localId, remoteId, data.copyOfRange(offset, end))
                awaitOkay()
                offset = end
            }
        }

        private fun awaitOkay() {
            while (true) {
                val message = readFor(localId)
                when (message.command) {
                    A_OKAY -> return
                    A_WRTE -> accept(message)
                    A_CLSE -> { closed = true; throw IOException("Die Uhr hat die Verbindung beendet") }
                }
            }
        }

        /** Reads output until the device closes the stream. */
        fun readToEnd(): ByteArray {
            while (!closed) {
                val message = readFor(localId)
                when (message.command) {
                    A_WRTE -> accept(message)
                    A_CLSE -> {
                        closed = true
                        send(A_CLSE, localId, remoteId)
                    }
                }
            }
            return received.toByteArray()
        }

        private fun accept(message: Message) {
            received.write(message.payload)
            send(A_OKAY, localId, remoteId)
        }
    }

    private fun open(destination: String): Stream {
        val localId = nextLocalId++
        send(A_OPEN, localId, 0, (destination + "\u0000").toByteArray(Charsets.UTF_8))
        while (true) {
            val message = readFor(localId)
            when (message.command) {
                A_OKAY -> return Stream(localId, message.arg0)
                A_CLSE -> throw IOException("Dienst auf der Uhr nicht verfügbar: ${destination.substringBefore(' ')}")
            }
        }
    }

    /** Next OKAY/WRTE/CLSE for our stream; other messages are skipped. */
    private fun readFor(localId: Int): Message {
        while (true) {
            val message = readMessage(input)
            if (message.command in setOf(A_OKAY, A_WRTE, A_CLSE) && message.arg1 == localId) return message
        }
    }

    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
        output.write(encode(command, arg0, arg1, payload))
        output.flush()
    }

    internal class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    /** The connection after STLS: TLS streams on the same socket. */
    internal class TlsChannel(val input: InputStream, val output: OutputStream, val closeable: Closeable)

    companion object {
        const val A_CNXN = 0x4e584e43
        const val A_AUTH = 0x48545541
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257
        const val A_STLS = 0x534c5453

        private const val A_VERSION = 0x01000001
        private const val A_STLS_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val HOST_BANNER = "host::features=shell_v2,cmd,abb_exec"

        /**
         * Connects to the Wireless debugging port at [host]:[port] (blocking).
         * [readTimeoutMs] bounds every read; a quick connection check passes a short one.
         */
        fun connect(host: String, port: Int, identity: AdbIdentity, readTimeoutMs: Int = 60_000): AdbClient {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), minOf(10_000, readTimeoutMs))
                socket.soTimeout = readTimeoutMs
                socket.tcpNoDelay = true
                return handshake(socket.getInputStream(), socket.getOutputStream(), socket) { _, _ ->
                    val tls = identity.sslContext().socketFactory.createSocket(socket, host, port, true) as SSLSocket
                    try {
                        tls.startHandshake()
                    } catch (error: SSLException) {
                        // adbd rejects the client certificate of an unknown key.
                        throw NotPairedException(error)
                    }
                    TlsChannel(tls.inputStream, tls.outputStream, tls)
                }
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }

        /** CNXN → STLS → TLS → CNXN. [upgrade] starts TLS on the same connection. */
        internal fun handshake(
            plainInput: InputStream,
            plainOutput: OutputStream,
            closeable: Closeable,
            upgrade: (InputStream, OutputStream) -> TlsChannel,
        ): AdbClient {
            val plain = DataInputStream(plainInput)
            plainOutput.write(encode(A_CNXN, A_VERSION, MAX_PAYLOAD, (HOST_BANNER + "\u0000").toByteArray()))
            plainOutput.flush()
            while (true) {
                val message = readMessage(plain)
                when (message.command) {
                    A_STLS -> break
                    // Legacy RSA auth: this is not a Wireless debugging port of a paired device.
                    A_AUTH -> throw NotPairedException()
                    A_CNXN -> throw IOException("Die Uhr verlangt keine verschlüsselte Verbindung (kein Wireless Debugging)")
                }
            }
            plainOutput.write(encode(A_STLS, A_STLS_VERSION, 0, ByteArray(0)))
            plainOutput.flush()
            val tls = upgrade(plainInput, plainOutput)
            val input = DataInputStream(tls.input)
            while (true) {
                val message = try {
                    readMessage(input)
                } catch (error: SSLException) {
                    throw NotPairedException(error)
                }
                if (message.command == A_CNXN) {
                    val banner = String(message.payload, Charsets.UTF_8).trimEnd('\u0000')
                    return AdbClient(input, tls.output, tls.closeable, message.arg1.coerceIn(4096, MAX_PAYLOAD), banner)
                }
            }
        }

        /** 24-byte header (little-endian) plus payload. */
        internal fun encode(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
            var checksum = 0
            for (b in payload) checksum += b.toInt() and 0xff
            return ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(arg0).putInt(arg1)
                .putInt(payload.size).putInt(checksum).putInt(command.inv())
                .put(payload)
                .array()
        }

        internal fun readMessage(input: DataInputStream): Message {
            val header = ByteArray(24)
            input.readFully(header)
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buffer.int
            val arg0 = buffer.int
            val arg1 = buffer.int
            val length = buffer.int
            buffer.int // checksum: not checked, adbd ≥ Android 9 sends 0
            val magic = buffer.int
            if (magic != command.inv() || length < 0 || length > MAX_PAYLOAD) {
                throw IOException("Ungültige ADB-Nachricht")
            }
            val payload = ByteArray(length)
            input.readFully(payload)
            return Message(command, arg0, arg1, payload)
        }
    }
}
