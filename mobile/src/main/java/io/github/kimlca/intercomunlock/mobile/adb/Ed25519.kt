// Derived from BoringSSL crypto/curve25519/spake25519.cc
// Copyright 2016 The BoringSSL Authors
// Licensed under the Apache License, Version 2.0: https://www.apache.org/licenses/LICENSE-2.0
//
// Modified: re-implemented in Kotlin for GalaxyTimerSync and WearIntercomUnlock
// (edwards25519 point arithmetic and encoding used by SPAKE2). This file is part of WearIntercomUnlock, licensed under the
// GNU General Public License v3.0 with an additional permission (see LICENSE and README.md).
// See THIRD_PARTY_NOTICES.md.

package io.github.kimlca.intercomunlock.mobile.adb

import java.math.BigInteger

/**
 * Minimal edwards25519 group arithmetic for [Spake2]: point addition, scalar
 * multiplication and the 32-byte point encoding. BigInteger based and not
 * constant time; it only runs once per pairing on a short-lived key.
 *
 * Follows the point encoding of RFC 8032 and BoringSSL's
 * `x25519_ge_frombytes_vartime` (the top bit of the y coordinate is ignored,
 * values of y ≥ p are taken mod p).
 */
internal object Ed25519 {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** Order of the prime-order subgroup. */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))

    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.shiftLeft(1).mod(P)
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    /** Point in extended coordinates (X:Y:Z:T) with x = X/Z, y = Y/Z, x·y = T/Z. */
    class Point internal constructor(
        internal val x: BigInteger,
        internal val y: BigInteger,
        internal val z: BigInteger,
        internal val t: BigInteger,
    ) {
        operator fun plus(other: Point): Point {
            // add-2008-hwcd-3, complete for a = -1 and non-square d.
            val a = (y - x).mod(P) * (other.y - other.x).mod(P) % P
            val b = (y + x) * (other.y + other.x) % P
            val c = t * D2 % P * other.t % P
            val d = z.shiftLeft(1) * other.z % P
            val e = (b - a).mod(P)
            val f = (d - c).mod(P)
            val g = (d + c) % P
            val h = (b + a) % P
            return Point(e * f % P, g * h % P, f * g % P, e * h % P)
        }

        operator fun unaryMinus(): Point = Point(x.negate().mod(P), y, z, t.negate().mod(P))

        operator fun minus(other: Point): Point = this + (-other)

        /** Multiplication by a non-negative integer of any size (not reduced mod [L]). */
        operator fun times(scalar: BigInteger): Point {
            require(scalar.signum() >= 0)
            var result = IDENTITY
            for (i in scalar.bitLength() - 1 downTo 0) {
                result += result
                if (scalar.testBit(i)) result += this
            }
            return result
        }

        fun affineX(): BigInteger = x * z.modInverse(P) % P
        fun affineY(): BigInteger = y * z.modInverse(P) % P

        /** 32 bytes: y little-endian, the sign of x in the top bit. */
        fun encode(): ByteArray {
            val zInv = z.modInverse(P)
            val ax = x * zInv % P
            val ay = y * zInv % P
            val out = littleEndian(ay, 32)
            if (ax.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        override fun equals(other: Any?): Boolean =
            other is Point && (x * other.z - other.x * z).mod(P).signum() == 0 &&
                (y * other.z - other.y * z).mod(P).signum() == 0

        override fun hashCode(): Int = encode().contentHashCode()
    }

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    /** The standard base point (y = 4/5, x even). */
    val BASE: Point = decode(
        hex("5866666666666666666666666666666666666666666666666666666666666666")
    ) ?: error("base point")

    fun fromAffine(x: BigInteger, y: BigInteger): Point = Point(x.mod(P), y.mod(P), BigInteger.ONE, x * y % P)

    /** Decodes a point; `null` if the bytes are not on the curve. */
    fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() ushr 7) and 1
        val yBytes = bytes.copyOf().also { it[31] = (it[31].toInt() and 0x7f).toByte() }
        val y = fromLittleEndian(yBytes).mod(P)
        val yy = y * y % P
        val u = (yy - BigInteger.ONE).mod(P)
        val v = (D * yy + BigInteger.ONE) % P
        // x = u·v³·(u·v⁷)^((p-5)/8)
        val v3 = v * v % P * v % P
        val v7 = v3 * v3 % P * v % P
        var x = u * v3 % P * (u * v7 % P).modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P) % P
        val check = v * x % P * x % P
        if (check != u) {
            if (check != u.negate().mod(P)) return null
            x = x * SQRT_M1 % P
        }
        if ((if (x.testBit(0)) 1 else 0) != sign) x = x.negate().mod(P)
        return fromAffine(x, y)
    }

    /** Little-endian bytes as a non-negative integer. */
    fun fromLittleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    fun littleEndian(value: BigInteger, size: Int): ByteArray {
        val big = value.toByteArray()
        val out = ByteArray(size)
        for (i in big.indices) {
            val target = big.size - 1 - i
            if (target < size) out[target] = big[i]
        }
        return out
    }

    fun hex(value: String): ByteArray = ByteArray(value.length / 2) { value.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private operator fun BigInteger.plus(other: BigInteger): BigInteger = add(other)
    private operator fun BigInteger.minus(other: BigInteger): BigInteger = subtract(other)
    private operator fun BigInteger.times(other: BigInteger): BigInteger = multiply(other)
    private operator fun BigInteger.rem(other: BigInteger): BigInteger = mod(other)
}
