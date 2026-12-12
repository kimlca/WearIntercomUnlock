// Derived from BoringSSL crypto/curve25519/spake25519.cc
// Copyright 2016 The BoringSSL Authors
// Licensed under the Apache License, Version 2.0: https://www.apache.org/licenses/LICENSE-2.0
//
// Modified: re-implemented in Kotlin for GalaxyTimerSync and WearIntercomUnlock
// (SPAKE2 protocol, points M and N, password scalar, transcript hash). This file is part of WearIntercomUnlock, licensed under the
// GNU General Public License v3.0 with an additional permission (see LICENSE and README.md).
// See THIRD_PARTY_NOTICES.md.

package io.github.kimlca.intercomunlock.mobile.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 over edwards25519, compatible with BoringSSL's `SPAKE2_*` functions,
 * which adbd uses for "Pair device with pairing code".
 *
 * Re-implemented from BoringSSL's `crypto/curve25519/spake25519.cc`
 * (Apache-2.0): the same points M and N, the same password scalar (including
 * the "password scalar hack" that adds multiples of the group order), and the
 * same transcript hash. adbd's client role is Alice with the names
 * "adb pair client\0" and "adb pair server\0".
 */
internal class Spake2(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private var privateKey: BigInteger = BigInteger.ZERO
    private var passwordScalar: BigInteger = BigInteger.ZERO
    private var passwordHash: ByteArray = ByteArray(0)
    private var myMessage: ByteArray? = null

    /** The 32-byte message for the peer. [privateSeed] is for tests only. */
    fun generateMessage(password: ByteArray, privateSeed: ByteArray? = null): ByteArray {
        check(myMessage == null) { "message already generated" }
        val seed = privateSeed ?: ByteArray(64).also(random::nextBytes)
        require(seed.size == 64)
        // x25519_sc_reduce, then multiply by the cofactor 8.
        privateKey = Ed25519.fromLittleEndian(seed).mod(Ed25519.L).shiftLeft(3)
        val p = Ed25519.BASE * privateKey

        passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
        var w = Ed25519.fromLittleEndian(passwordHash).mod(Ed25519.L)
        // BoringSSL makes the password scalar a multiple of 8 by adding l, 2l and 4l.
        if (w.testBit(0)) w = w.add(Ed25519.L)
        if (w.testBit(1)) w = w.add(Ed25519.L.shiftLeft(1))
        if (w.testBit(2)) w = w.add(Ed25519.L.shiftLeft(2))
        passwordScalar = w

        val mask = (if (role == Role.ALICE) M else N) * passwordScalar
        return (p + mask).encode().also { myMessage = it }
    }

    /** The 64-byte shared key, or `null` if the peer's message is not a curve point. */
    fun processMessage(theirMessage: ByteArray): ByteArray? {
        val mine = checkNotNull(myMessage) { "generateMessage first" }
        if (theirMessage.size != 32) return null
        val qStar = Ed25519.decode(theirMessage) ?: return null
        val peersMask = (if (role == Role.ALICE) N else M) * passwordScalar
        val shared = ((qStar - peersMask) * privateKey).encode()

        val sha = MessageDigest.getInstance("SHA-512")
        fun add(data: ByteArray) {
            sha.update(Ed25519.littleEndian(BigInteger.valueOf(data.size.toLong()), 8))
            sha.update(data)
        }
        if (role == Role.ALICE) {
            add(myName); add(theirName); add(mine); add(theirMessage)
        } else {
            add(theirName); add(myName); add(theirMessage); add(mine)
        }
        add(shared)
        add(passwordHash)
        return sha.digest()
    }

    companion object {
        /** BoringSSL's M and N: hash-derived points, see spake25519.cc. */
        val M: Ed25519.Point = Ed25519.decode(
            Ed25519.hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
        ) ?: error("M")
        val N: Ed25519.Point = Ed25519.decode(
            Ed25519.hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")
        ) ?: error("N")

        /** C strings including the terminating NUL, as adbd passes them (sizeof). */
        val ADB_CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        val ADB_SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    }
}
