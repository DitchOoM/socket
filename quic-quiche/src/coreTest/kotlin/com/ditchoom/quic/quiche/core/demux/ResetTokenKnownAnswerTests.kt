package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.SystemEntropy
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.sha256Into
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A reset token is the first 16 bytes of HMAC-SHA256 (RFC 2104) under the key of the domain word "SRST_TOK" and the
 * id's two halves, each eight bytes big-endian: checked against the platform's own SHA-256, so a server built with this
 * code and one built before it derive the same token for a shared key.
 */
class ResetTokenKnownAnswerTests {
    @Test
    fun eachTokenIsTheKeyedHmacOfTheDomainAndTheIdByThePlatformsSha256() {
        val key = ResetKey.Shared.drawn()
        val tokens = ResetTokens(key, SystemEntropy.shared)
        val out = nativeBytes(ResetTokens.TOKEN_BYTES)
        val random = Random(SEED)
        try {
            repeat(IDS) {
                val c0 = random.nextLong()
                val c1 = random.nextLong()
                tokens.write(c0, c1, out, 0)
                val written = (0 until ResetTokens.TOKEN_BYTES).map { out.byteAt(it).toByte() }
                val expected = hmac(key.words, longArrayOf(DOMAIN, c0, c1)).take(ResetTokens.TOKEN_BYTES)
                assertEquals(expected, written, "the token written for id $c0/$c1")
                val spare = tokens.spare(c0, c1)
                assertEquals(expected, bigEndian(spare.token0) + bigEndian(spare.token1), "the token of spare id $c0/$c1")
            }
        } finally {
            out.free()
            tokens.free()
        }
    }

    private fun hmac(
        key: LongArray,
        message: LongArray,
    ): List<Byte> {
        val inner = sha256(LongArray(BLOCK_LONGS) { (key.getOrElse(it) { 0L }) xor IPAD } + message)
        return sha256Bytes(LongArray(BLOCK_LONGS) { (key.getOrElse(it) { 0L }) xor OPAD }, inner)
    }

    private fun sha256(longs: LongArray): List<Byte> = sha256Bytes(longs, emptyList())

    private fun sha256Bytes(
        longs: LongArray,
        tail: List<Byte>,
    ): List<Byte> {
        val input = BufferPool.io.allocate((longs.size * Long.SIZE_BYTES + tail.size).bytes)
        for (word in longs) input.writeLong(word)
        for (b in tail) input.writeByte(b)
        input.resetForRead()
        val digest = BufferPool.io.allocate(DIGEST_BYTES.bytes)
        try {
            sha256Into(input, digest)
            digest.resetForRead()
            return List(DIGEST_BYTES) { digest.readByte() }
        } finally {
            input.freeNativeMemory()
            digest.freeNativeMemory()
        }
    }

    private fun bigEndian(word: Long): List<Byte> = List(Long.SIZE_BYTES) { (word ushr (56 - 8 * it)).toByte() }

    private companion object {
        const val IDS = 64
        const val SEED = 47374974260L
        const val BLOCK_LONGS = 8
        const val DIGEST_BYTES = 32
        const val IPAD = 0x3636363636363636L
        const val OPAD = 0x5C5C5C5C5C5C5C5CL
        const val DOMAIN = 0x535253545F544F4BL
    }
}
