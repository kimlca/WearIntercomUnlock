package io.github.kimlca.intercomunlock.mobile.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class AdbProtocolTest {
    private fun <T> async(block: () -> T): Future<T> = Executors.newSingleThreadExecutor().submit(Callable { block() })

    /** Two pipes: what the client writes, the fake device reads, and the other way round. */
    private class Link {
        val toDevice = PipedInputStream(1 shl 20)
        val clientOut = PipedOutputStream(toDevice)
        val toClient = PipedInputStream(1 shl 20)
        val deviceOut = PipedOutputStream(toClient)
    }

    @Test
    fun hkdfMatchesRfc5869TestCase3() {
        // RFC 5869 A.3: SHA-256, empty salt, empty info.
        val okm = AdbPairing.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.joinToString("") { "%02x".format(it) }
        )
    }

    /** A fake adbd: SPAKE2 as Bob, then PeerInfo, as pairing_connection.cpp does. */
    private fun pairWith(deviceCode: String, clientCode: String) {
        val link = Link()
        val exported = ByteArray(64) { 7 }
        val device = async {
            val input = DataInputStream(link.toDevice)
            val output = DataOutputStream(link.deviceOut)
            val bob = Spake2(Spake2.Role.BOB, Spake2.ADB_SERVER_NAME, Spake2.ADB_CLIENT_NAME)
            fun read(): ByteArray {
                assertEquals(1, input.readUnsignedByte())
                input.readUnsignedByte()
                return ByteArray(input.readInt()).also { input.readFully(it) }
            }
            fun write(type: Int, payload: ByteArray) {
                output.writeByte(1); output.writeByte(type); output.writeInt(payload.size); output.write(payload)
                output.flush()
            }
            val aliceMessage = read()
            write(0, bob.generateMessage(deviceCode.toByteArray() + exported))
            val cipher = AdbPairing.PairingCipher(bob.processMessage(aliceMessage)!!)
            val peerInfo = cipher.decrypt(read())
            if (peerInfo == null) {
                link.deviceOut.close() // adbd drops the connection on a wrong code
                return@async null
            }
            write(1, cipher.encrypt(ByteArray(8192).also { it[0] = 1 }))
            peerInfo
        }
        try {
            AdbPairing.exchange(
                link.toClient, link.clientOut, clientCode.toByteArray() + exported,
                "QUJD name\u0000".toByteArray()
            )
        } finally {
            val peerInfo = device.get(10, TimeUnit.SECONDS)
            if (peerInfo != null) {
                assertEquals(8192, peerInfo.size)
                assertEquals(0, peerInfo[0].toInt())
                assertEquals("QUJD name", String(peerInfo, 1, 9))
            }
        }
    }

    @Test
    fun pairingSucceedsWithTheRightCode() = pairWith("482915", "482915")

    @Test(expected = IOException::class)
    fun pairingFailsWithAWrongCode() = pairWith("482915", "482916")

    /** Fake adbd for the TLS-mode connection; TLS itself is replaced by the plain pipes. */
    private class FakeDevice(private val link: Link, private val maxData: Int) {
        val input = DataInputStream(link.toDevice)
        fun read() = AdbClient.readMessage(input)
        fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
            link.deviceOut.write(AdbClient.encode(command, arg0, arg1, payload))
            link.deviceOut.flush()
        }

        fun handshake() {
            val cnxn = read()
            assertEquals(AdbClient.A_CNXN, cnxn.command)
            assertTrue(String(cnxn.payload).startsWith("host::"))
            send(AdbClient.A_STLS, 0x01000000, 0)
            assertEquals(AdbClient.A_STLS, read().command)
            send(AdbClient.A_CNXN, 0x01000001, maxData, "device::ro.product.model=SM-L715F;features=cmd\u0000".toByteArray())
        }

        /** Accepts the next OPEN and answers OKAY; returns (destination, localId). */
        fun acceptOpen(remoteId: Int): Pair<String, Int> {
            val open = read()
            assertEquals(AdbClient.A_OPEN, open.command)
            send(AdbClient.A_OKAY, remoteId, open.arg0)
            return String(open.payload).trimEnd('\u0000') to open.arg0
        }

        fun reply(remoteId: Int, localId: Int, text: String) {
            send(AdbClient.A_WRTE, remoteId, localId, text.toByteArray())
            assertEquals(AdbClient.A_OKAY, read().command)
            send(AdbClient.A_CLSE, remoteId, localId)
            assertEquals(AdbClient.A_CLSE, read().command)
        }
    }

    private fun connect(link: Link): AdbClient =
        AdbClient.handshake(link.toClient, link.clientOut, Closeable { }) { _, _ ->
            AdbClient.TlsChannel(link.toClient, link.clientOut, Closeable { })
        }

    @Test
    fun runsShellCommandsAfterTheTlsHandshake() {
        val link = Link()
        val device = FakeDevice(link, 4096)
        val worker = async {
            device.handshake()
            val (destination, localId) = device.acceptOpen(remoteId = 77)
            device.reply(77, localId, "Added: io.github.kimlca.intercomunlock\n")
            destination
        }
        val client = connect(link)
        assertEquals("SM-L715F", client.model)
        assertEquals("Added: io.github.kimlca.intercomunlock\n", client.shell("dumpsys deviceidle whitelist +io.github.kimlca.intercomunlock"))
        assertEquals("shell:dumpsys deviceidle whitelist +io.github.kimlca.intercomunlock", worker.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun installStreamsTheApkInChunksOfMaxData() {
        val link = Link()
        val device = FakeDevice(link, 4096)
        val apk = ByteArray(10_000) { (it * 31).toByte() }
        val worker = async {
            device.handshake()
            val (destination, localId) = device.acceptOpen(remoteId = 9)
            val received = ByteArrayOutputStream()
            val chunks = ArrayList<Int>()
            while (received.size() < apk.size) {
                val message = device.read()
                assertEquals(AdbClient.A_WRTE, message.command)
                chunks += message.payload.size
                received.write(message.payload)
                device.send(AdbClient.A_OKAY, 9, localId)
            }
            device.reply(9, localId, "Success\n")
            Triple(destination, received.toByteArray(), chunks)
        }
        val client = connect(link)
        var lastProgress = 0L
        val answer = client.install(apk.inputStream(), apk.size.toLong()) { lastProgress = it }
        assertEquals("Success", answer)
        assertEquals(apk.size.toLong(), lastProgress)
        val (destination, received, chunks) = worker.get(10, TimeUnit.SECONDS)
        assertEquals("exec:cmd package install -S 10000", destination)
        assertArrayEquals(apk, received)
        assertEquals(listOf(4096, 4096, 1808), chunks)
    }

    @Test(expected = AdbClient.NotPairedException::class)
    fun legacyAuthMeansNotPaired() {
        val link = Link()
        async {
            FakeDevice(link, 4096).apply {
                read()
                send(0x48545541, 1, 0, ByteArray(20)) // AUTH token
            }
        }
        connect(link)
    }

    @Test
    fun identityHasAValidCertificateAndAndroidPublicKey() {
        val dir = Files.createTempDirectory("adb").toFile()
        val identity = AdbIdentity.loadOrCreate(dir)
        val again = AdbIdentity.loadOrCreate(dir)
        assertArrayEquals(identity.certificate.encoded, again.certificate.encoded)

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(identity.certificate.encoded.inputStream()) as X509Certificate
        cert.checkValidity()
        cert.verify(cert.publicKey)
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(identity.privateKey); update(byteArrayOf(1, 2, 3))
        }.sign()
        assertTrue(Signature.getInstance("SHA256withRSA").apply {
            initVerify(cert.publicKey); update(byteArrayOf(1, 2, 3))
        }.verify(signature))

        val encoded = AdbIdentity.encodeAndroidPublicKey(identity.publicKey)
        assertEquals(524, encoded.size)
        assertEquals(64, encoded[0].toInt())
        val n0inv = java.nio.ByteBuffer.wrap(encoded, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        val n0 = identity.publicKey.modulus.toLong() and 0xffffffffL
        assertEquals(0xffffffffL, (n0 * n0inv) and 0xffffffffL) // n0inv = -1/n0 mod 2^32

        val text = String(identity.adbPublicKey("IntercomUnlock@Phone"))
        assertTrue(text.endsWith(" IntercomUnlock@Phone\u0000"))
        assertArrayEquals(encoded, java.util.Base64.getDecoder().decode(text.substringBefore(' ')))
        dir.deleteRecursively()
    }
}
