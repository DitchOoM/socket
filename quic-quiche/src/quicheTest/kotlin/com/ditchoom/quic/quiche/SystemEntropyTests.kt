package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QUIC_MAX_CONN_ID_LEN
import com.ditchoom.sansio.SystemEntropy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the ids an endpoint issues are drawn from. No seed reaches it, so these assert what a fresh draw must be,
 * not which bytes it is.
 */
class SystemEntropyTests {
    private val factory = BufferFactory.deterministic()

    @Test
    fun anIssuedIdIs16BytesAndConsecutiveIdsDiffer() {
        // 16, not the RFC 9000 maximum of 20: 128 random bits, and four bytes fewer in every short-header packet
        // the peer sends.
        val a = SystemEntropy.shared.connectionId(factory)
        val b = SystemEntropy.shared.connectionId(factory)
        try {
            assertEquals(16, QUIC_ISSUED_CONN_ID_LEN)
            assertEquals(QUIC_ISSUED_CONN_ID_LEN, a.remaining(), "an issued id must be the issued length")
            assertEquals(QUIC_ISSUED_CONN_ID_LEN, b.remaining(), "an issued id must be the issued length")
            assertTrue(QUIC_ISSUED_CONN_ID_LEN <= QUIC_MAX_CONN_ID_LEN)
            assertFalse(a.contentEquals(b), "two issued ids were the same 128 bits")
        } finally {
            a.freeNativeMemory()
            b.freeNativeMemory()
        }
    }

    @Test
    fun drawsDoNotRepeat() {
        val shared = List(DRAWS) { SystemEntropy.shared.nextLong() }
        val own = SystemEntropy.unshared().let { source -> List(DRAWS) { source.nextLong() } }
        assertEquals(2 * DRAWS, (shared + own).toSet().size, "a 64-bit draw repeated within ${2 * DRAWS}")
    }

    @Test
    fun drawsAreNotAllOfOneSign() {
        // A source that lost its top bit (a 63-bit or a 32-bit generator widened) draws no negative long.
        val draws = List(DRAWS) { SystemEntropy.shared.nextLong() }
        assertTrue(draws.any { it < 0 } && draws.any { it > 0 }, "$DRAWS draws were all of one sign")
    }

    private companion object {
        const val DRAWS = 256
    }
}
