package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed

/**
 * The SHA-256 (FIPS 180-4) of what [input] holds from its position to its limit, 32 bytes ready to be read; the position does not move. In common
 * code and in the words of the standard, so that a key pin can be made on every platform from a certificate without a digest of the platform's:
 * it is made once for each pin, never on a path of data, and reads the input in place.
 */
internal fun sha256Of(input: ReadBuffer): ReadBuffer {
    val start = input.position()
    val length = input.remaining()
    // The message, a 0x80, zeros, and its length in bits as 64 bits: a whole number of 64-byte blocks.
    val total = (length + 1 + LENGTH_BYTES + BLOCK - 1) / BLOCK * BLOCK
    val bits = length.toLong() * 8

    fun byteAt(i: Int): Int =
        when {
            i < length -> input[start + i].toInt() and 0xFF
            i == length -> 0x80
            i >= total - LENGTH_BYTES -> ((bits ushr ((total - 1 - i) * 8)) and 0xFF).toInt()
            else -> 0
        }

    val h = H0.copyOf()
    val w = IntArray(64)
    for (block in 0 until total / BLOCK) {
        val base = block * BLOCK
        // per-block: 16 words read, 48 expanded; a key pin is hashed once
        for (t in 0 until 16) {
            val at = base + t * 4
            w[t] = (byteAt(at) shl 24) or (byteAt(at + 1) shl 16) or (byteAt(at + 2) shl 8) or byteAt(at + 3)
        }
        for (t in 16 until 64) {
            val s0 = w[t - 15].rotr(7) xor w[t - 15].rotr(18) xor (w[t - 15] ushr 3)
            val s1 = w[t - 2].rotr(17) xor w[t - 2].rotr(19) xor (w[t - 2] ushr 10)
            w[t] = w[t - 16] + s0 + w[t - 7] + s1
        }
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        var f = h[5]
        var g = h[6]
        var hh = h[7]
        for (t in 0 until 64) {
            val t1 = hh + (e.rotr(6) xor e.rotr(11) xor e.rotr(25)) + ((e and f) xor (e.inv() and g)) + K[t] + w[t]
            val t2 = (a.rotr(2) xor a.rotr(13) xor a.rotr(22)) + ((a and b) xor (a and c) xor (b and c))
            hh = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
        h[5] += f
        h[6] += g
        h[7] += hh
    }
    val out = BufferFactory.managed().allocate(32.bytes)
    for (word in h) out.writeInt(word)
    out.resetForRead()
    return out
}

private fun Int.rotr(n: Int): Int = (this ushr n) or (this shl (32 - n))

private const val BLOCK = 64
private const val LENGTH_BYTES = 8

private val H0 =
    intArrayOf(
        0x6a09e667,
        -0x4498517b,
        0x3c6ef372,
        -0x5ab00ac6,
        0x510e527f,
        -0x64fa9774,
        0x1f83d9ab,
        0x5be0cd19,
    )

private val K =
    intArrayOf(
        0x428a2f98,
        0x71374491,
        -0x4a3f0431,
        -0x164a245b,
        0x3956c25b,
        0x59f111f1,
        -0x6dc07d5c,
        -0x54e3a12b,
        -0x27f85568,
        0x12835b01,
        0x243185be,
        0x550c7dc3,
        0x72be5d74,
        -0x7f214e02,
        -0x6423f959,
        -0x3e640e8c,
        -0x1b64963f,
        -0x1041b87a,
        0x0fc19dc6,
        0x240ca1cc,
        0x2de92c6f,
        0x4a7484aa,
        0x5cb0a9dc,
        0x76f988da,
        -0x67c1aeae,
        -0x57ce3993,
        -0x4ffcd838,
        -0x40a68039,
        -0x391ff40d,
        -0x2a586eb9,
        0x06ca6351,
        0x14292967,
        0x27b70a85,
        0x2e1b2138,
        0x4d2c6dfc,
        0x53380d13,
        0x650a7354,
        0x766a0abb,
        -0x7e3d36d2,
        -0x6d8dd37b,
        -0x5d40175f,
        -0x57e599b5,
        -0x3db47490,
        -0x3893ae5d,
        -0x2e6d17e7,
        -0x2966f9dc,
        -0xbf1ca7b,
        0x106aa070,
        0x19a4c116,
        0x1e376c08,
        0x2748774c,
        0x34b0bcb5,
        0x391c0cb3,
        0x4ed8aa4a,
        0x5b9cca4f,
        0x682e6ff3,
        0x748f82ee,
        0x78a5636f,
        -0x7b3787ec,
        -0x7338fdf8,
        -0x6f410006,
        -0x5baf9315,
        -0x41065c09,
        -0x398e870e,
    )
