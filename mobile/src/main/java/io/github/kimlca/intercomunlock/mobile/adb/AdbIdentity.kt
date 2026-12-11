package io.github.kimlca.intercomunlock.mobile.adb

import android.annotation.SuppressLint

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * The phone's ADB identity: an RSA key, like `~/.android/adbkey` on a
 * computer, and a self-signed certificate for the TLS connections. Created
 * once and kept in the app's private storage, so the watch only has to be
 * paired once.
 */
internal class AdbIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val publicKey: RSAPublicKey get() = certificate.publicKey as RSAPublicKey

    /** "<base64 key> <name>\0", the form adbd stores in adb_keys and expects in the pairing PeerInfo. */
    fun adbPublicKey(name: String): ByteArray =
        (Base64.getEncoder().encodeToString(encodeAndroidPublicKey(publicKey)) + " " + name + "\u0000")
            .toByteArray(Charsets.UTF_8)

    /**
     * TLS 1.3 with this identity as client certificate. adbd's own certificate is
     * not checked: the trust is established by the pairing code, and adbd decides
     * by our key whether it accepts the connection.
     */
    fun sslContext(): SSLContext = SSLContext.getInstance("TLSv1.3").apply {
        init(arrayOf(keyManager()), arrayOf(trustAll), null)
    }

    private fun keyManager() = object : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
            ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?) = privateKey
    }

    companion object {
        private const val ALIAS = "adbkey"
        private const val KEY_FILE = "adbkey.pk8"
        private const val CERT_FILE = "adbkey.crt"

        /** Loads the identity from [dir] or creates it there. */
        fun loadOrCreate(dir: File): AdbIdentity {
            dir.mkdirs()
            val keyFile = File(dir, KEY_FILE)
            val certFile = File(dir, CERT_FILE)
            if (keyFile.isFile && certFile.isFile) {
                runCatching {
                    val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val cert = certFile.inputStream().use {
                        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
                    }
                    return AdbIdentity(key, cert)
                }
            }
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val certBytes = selfSignedCertificate(pair.public, pair.private)
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(certBytes.inputStream()) as X509Certificate
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(certBytes)
            return AdbIdentity(pair.private, cert)
        }

        /** Size of the modulus adbd expects (2048 bit). */
        private const val MODULUS_BYTES = 256

        /**
         * adbd's `RSAPublicKey` struct (libcrypto_utils android_pubkey): modulus size in
         * words, n0inv, modulus and R² mod N little-endian, exponent. 524 bytes.
         */
        fun encodeAndroidPublicKey(key: RSAPublicKey): ByteArray {
            val n = key.modulus
            require(n.bitLength() == MODULUS_BYTES * 8) { "RSA-2048 erwartet" }
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = r32.subtract(n.mod(r32).modInverse(r32))
            val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8).modPow(BigInteger.valueOf(2), n)
            return ByteBuffer.allocate(4 + 4 + MODULUS_BYTES * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(MODULUS_BYTES / 4)
                .putInt(n0inv.toInt())
                .put(Ed25519.littleEndian(n, MODULUS_BYTES))
                .put(Ed25519.littleEndian(rr, MODULUS_BYTES))
                .putInt(key.publicExponent.toInt())
                .array()
        }

        /** A minimal self-signed X.509 v3 certificate (SHA-256 with RSA). */
        fun selfSignedCertificate(publicKey: PublicKey, privateKey: PrivateKey): ByteArray {
            val sha256WithRsa = der(0x30, oid(1, 2, 840, 113549, 1, 1, 11), byteArrayOf(0x05, 0x00))
            val name = der(
                0x30,
                der(0x31, der(0x30, oid(2, 5, 4, 3), der(0x0c, "IntercomUnlock".toByteArray(Charsets.UTF_8))))
            )
            val validity = der(
                0x30,
                der(0x17, "250101000000Z".toByteArray(Charsets.US_ASCII)),
                der(0x18, "20991231235959Z".toByteArray(Charsets.US_ASCII)),
            )
            val tbs = der(
                0x30,
                der(0xa0, der(0x02, byteArrayOf(2))), // version v3
                der(0x02, byteArrayOf(1)), // serial number
                sha256WithRsa,
                name,
                validity,
                name,
                publicKey.encoded, // SubjectPublicKeyInfo
            )
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(privateKey)
                update(tbs)
                sign()
            }
            return der(0x30, tbs, sha256WithRsa, der(0x03, byteArrayOf(0) + signature))
        }

        private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
            val out = ByteArrayOutputStream()
            out.write(tag)
            when {
                body.size < 0x80 -> out.write(body.size)
                body.size < 0x100 -> { out.write(0x81); out.write(body.size) }
                else -> { out.write(0x82); out.write(body.size shr 8); out.write(body.size and 0xff) }
            }
            out.write(body)
            return out.toByteArray()
        }

        private fun oid(vararg arcs: Long): ByteArray {
            val out = ByteArrayOutputStream()
            out.write((arcs[0] * 40 + arcs[1]).toInt())
            for (arc in arcs.drop(2)) {
                val groups = ArrayList<Int>()
                var value = arc
                do {
                    groups.add((value and 0x7f).toInt())
                    value = value shr 7
                } while (value > 0)
                for (i in groups.indices.reversed()) out.write(groups[i] or if (i > 0) 0x80 else 0)
            }
            return der(0x06, out.toByteArray())
        }

        // Intentional: adbd uses a self-signed certificate. Trust comes from the pairing code
        // (SPAKE2), and adbd decides by our key whether it accepts the connection.
        @SuppressLint("CustomX509TrustManager")
        private val trustAll = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }
}
