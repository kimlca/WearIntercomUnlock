package io.github.kimlca.intercomunlock.mobile.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

class Spake2Test {
    private fun le(hex: String) = Ed25519.fromLittleEndian(Ed25519.hex(hex))

    @Test
    fun basePointRoundTripsAndHasOrderL() {
        assertEquals(
            "5866666666666666666666666666666666666666666666666666666666666666",
            Ed25519.BASE.encode().joinToString("") { "%02x".format(it) }
        )
        assertEquals(Ed25519.IDENTITY, Ed25519.BASE * Ed25519.L)
    }

    @Test
    fun pointsMAndNMatchBoringSsl() {
        // Coordinates from the comment in BoringSSL's spake25519.cc.
        assertEquals(
            BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
            Spake2.M.affineX()
        )
        assertEquals(
            BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"),
            Spake2.M.affineY()
        )
        assertEquals(
            BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
            Spake2.N.affineX()
        )
        assertEquals(
            BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"),
            Spake2.N.affineY()
        )
    }

    /** Entries 2 and 15 of kSpakeMSmallPrecomp/kSpakeNSmallPrecomp: k·M and k·N for large k. */
    @Test
    fun scalarMultiplicationMatchesBoringSslPrecomputedTables() {
        val k2 = BigInteger.ONE.shiftLeft(64)
        val k15 = BigInteger.ONE.add(BigInteger.ONE.shiftLeft(64)).add(BigInteger.ONE.shiftLeft(128))
            .add(BigInteger.ONE.shiftLeft(192))
        fun check(point: Ed25519.Point, k: BigInteger, x: String, y: String) {
            val result = point * k
            assertEquals(le(x), result.affineX())
            assertEquals(le(y), result.affineY())
        }
        check(
            Spake2.M, k2,
            "0389afc0612d9e35eb0e03e0b7fba5bc44be0c890a0fd659479ee63d369dff44",
            "5eacabe53ad5b0359f6d7fbac0850ef4703f13904c501aeec5eb69fe9842871d"
        )
        check(
            Spake2.M, k15,
            "f3ddecf1a979e9e985d791c731623cd2902c9ca456377bbe4058c0818322e813",
            "7918db3a1b310d006c22627570d8965999447971a6768128b265e84714c63906"
        )
        check(
            Spake2.N, k2,
            "93f157976ef06e45374af40b1851f54f673cdcec84edd0ebcafbdbff7feba823",
            "688713646a10f745e00f3221597c0e50ad56d712697b58f8b93ba5bb4d1b871c"
        )
        check(
            Spake2.N, k15,
            "caf5ffe036cef3e2b79c02e99ed2bc872f3d9a1d8fc572b8a201d468b1841610",
            "f6f35225d9dc4cdd0fd64acf60967ecc420f649d72460407f25bf407d1f45971"
        )
    }

    @Test
    fun aliceAndBobAgreeOnlyWithTheSamePassword() {
        fun run(alicePassword: String, bobPassword: String): Pair<ByteArray?, ByteArray?> {
            val alice = Spake2(Spake2.Role.ALICE, Spake2.ADB_CLIENT_NAME, Spake2.ADB_SERVER_NAME)
            val bob = Spake2(Spake2.Role.BOB, Spake2.ADB_SERVER_NAME, Spake2.ADB_CLIENT_NAME)
            val a = alice.generateMessage(alicePassword.toByteArray())
            val b = bob.generateMessage(bobPassword.toByteArray())
            return alice.processMessage(b) to bob.processMessage(a)
        }
        val (same1, same2) = run("123456", "123456")
        assertNotNull(same1)
        assertEquals(64, same1!!.size)
        assertArrayEquals(same1, same2)
        val (other1, other2) = run("123456", "123457")
        assertFalse(other1!!.contentEquals(other2))
    }

    @Test
    fun rejectsMessagesThatAreNotCurvePoints() {
        var y = BigInteger.valueOf(2)
        while (Ed25519.decode(Ed25519.littleEndian(y, 32)) != null) y = y.add(BigInteger.ONE)
        val alice = Spake2(Spake2.Role.ALICE, Spake2.ADB_CLIENT_NAME, Spake2.ADB_SERVER_NAME)
        alice.generateMessage("123456".toByteArray())
        assertNull(alice.processMessage(Ed25519.littleEndian(y, 32)))
        assertNull(alice.processMessage(ByteArray(31)))
    }

    @Test
    fun aliceMessageIsDeterministicForAGivenSeed() {
        val seed = ByteArray(64) { it.toByte() }
        val first = Spake2(Spake2.Role.ALICE, Spake2.ADB_CLIENT_NAME, Spake2.ADB_SERVER_NAME)
            .generateMessage("123456".toByteArray(), seed)
        val second = Spake2(Spake2.Role.ALICE, Spake2.ADB_CLIENT_NAME, Spake2.ADB_SERVER_NAME)
            .generateMessage("123456".toByteArray(), seed)
        assertArrayEquals(first, second)
        assertNotNull(Ed25519.decode(first))
    }
}
