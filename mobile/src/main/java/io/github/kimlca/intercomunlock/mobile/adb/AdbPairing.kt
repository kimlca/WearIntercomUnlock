package io.github.kimlca.intercomunlock.mobile.adb

import android.net.ssl.SSLSockets
import androidx.annotation.RequiresApi
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/**
 * "Pair device with pairing code" (Wireless debugging, Android 11+), client side.
 *
 * Protocol of AOSP `packages/modules/adb/pairing_connection` and `pairing_auth`:
 * 1. TLS 1.3 to the pairing port, both sides with self-signed certificates.
 * 2. SPAKE2 with password = pairing code + 64 bytes exported from the TLS session
 *    (label "adb-label\0"), so a relayed TLS session cannot be used.
 * 3. Both send their PeerInfo (our public key), encrypted with AES-128-GCM under a
 *    key derived from the SPAKE2 key (HKDF-SHA256, info
 *    "adb pairing_auth aes-128-gcm key"). A wrong code makes decryption fail.
 *
 * Packets: version (1 byte, = 1), type (1 byte: 0 SPAKE2 message, 1 PeerInfo),
 * payload length (4 bytes, big-endian), payload.
 */
internal object AdbPairing {
    private const val HEADER_VERSION: Int = 1
    private const val TYPE_SPAKE2: Int = 0
    private const val TYPE_PEER_INFO: Int = 1
    private const val PEER_INFO_SIZE = 8192
    private const val PEER_TYPE_RSA_PUB_KEY: Int = 0
    private const val MAX_PAYLOAD = 2 * PEER_INFO_SIZE
    private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    private const val EXPORTED_KEY_SIZE = 64

    class WrongCodeException : IOException("Kopplungscode falsch oder abgelaufen")

    /**
     * Pairs with adbd at [host]:[port] using the 6-digit [code] shown on the watch.
     * Blocking; call from a background thread.
     */
    // SSLSockets.exportKeyingMaterial needs API 31 (the GalaxyTimerSync original said 29).
    @RequiresApi(31)
    fun pair(host: String, port: Int, code: String, identity: AdbIdentity, deviceName: String) {
        Socket().use { raw ->
            raw.connect(InetSocketAddress(host, port), 10_000)
            raw.soTimeout = 15_000
            raw.tcpNoDelay = true
            val tls = identity.sslContext().socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.use {
                tls.startHandshake()
                val exported = SSLSockets.exportKeyingMaterial(tls, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_SIZE)
                    ?: throw IOException("TLS-Schlüsselexport nicht verfügbar")
                exchange(
                    tls.inputStream, tls.outputStream,
                    code.toByteArray(Charsets.UTF_8) + exported,
                    identity.adbPublicKey(deviceName),
                )
            }
        }
    }

    /** Steps 2 and 3 on an established channel. Separate from TLS so tests can drive it. */
    internal fun exchange(input: InputStream, output: OutputStream, password: ByteArray, publicKey: ByteArray) {
        val reader = DataInputStream(input)
        val writer = DataOutputStream(output)
        val spake = Spake2(Spake2.Role.ALICE, Spake2.ADB_CLIENT_NAME, Spake2.ADB_SERVER_NAME)
        writePacket(writer, TYPE_SPAKE2, spake.generateMessage(password))
        val theirMessage = readPacket(reader, TYPE_SPAKE2)
        val sharedKey = spake.processMessage(theirMessage) ?: throw WrongCodeException()
        val cipher = PairingCipher(sharedKey)

        val peerInfo = ByteArray(PEER_INFO_SIZE)
        peerInfo[0] = PEER_TYPE_RSA_PUB_KEY.toByte()
        require(publicKey.size <= PEER_INFO_SIZE - 1)
        publicKey.copyInto(peerInfo, 1)
        writePacket(writer, TYPE_PEER_INFO, cipher.encrypt(peerInfo))
        val theirs = cipher.decrypt(readPacket(reader, TYPE_PEER_INFO)) ?: throw WrongCodeException()
        if (theirs.size != PEER_INFO_SIZE) throw IOException("Unerwartete Antwort beim Koppeln")
    }

    private fun writePacket(out: DataOutputStream, type: Int, payload: ByteArray) {
        out.writeByte(HEADER_VERSION)
        out.writeByte(type)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream, expectedType: Int): ByteArray {
        val version = input.readUnsignedByte()
        val type = input.readUnsignedByte()
        val size = input.readInt()
        if (version != HEADER_VERSION || type != expectedType || size <= 0 || size > MAX_PAYLOAD) {
            // adbd closes the connection or answers out of order when the code is wrong.
            throw WrongCodeException()
        }
        return ByteArray(size).also { input.readFully(it) }
    }

    /** AES-128-GCM with separate little-endian message counters as nonces (pairing_auth/aes_128_gcm.cpp). */
    internal class PairingCipher(sharedKey: ByteArray) {
        private val key = SecretKeySpec(hkdfSha256(sharedKey, "adb pairing_auth aes-128-gcm key".toByteArray(), 16), "AES")
        private var encryptCounter = 0L
        private var decryptCounter = 0L

        fun encrypt(plain: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, encryptCounter++).doFinal(plain)

        fun decrypt(sealed: ByteArray): ByteArray? =
            runCatching { cipher(Cipher.DECRYPT_MODE, decryptCounter++).doFinal(sealed) }.getOrNull()

        private fun cipher(mode: Int, counter: Long): Cipher {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(counter).array()
            return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, nonce)) }
        }
    }

    /** RFC 5869 HKDF with SHA-256 and no salt. */
    internal fun hkdfSha256(inputKey: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(inputKey)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val n = minOf(previous.size, length - offset)
            previous.copyInto(out, offset, 0, n)
            offset += n
            counter++
        }
        return out
    }
}
