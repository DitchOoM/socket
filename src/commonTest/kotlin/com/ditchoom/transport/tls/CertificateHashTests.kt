package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail

/** A hash is 32 bytes and nothing else, equal by what it holds. */
class CertificateHashTests {
    private fun digest(
        size: Int,
        first: Int = 0,
    ) = BufferFactory.Default.allocate(size.bytes).apply {
        for (i in 0 until size) writeByte((first + i).toByte())
        resetForRead()
    }

    private fun hash(first: Int) = CertificateHash.sha256(digest(32, first)).fold({ it }, { fail("$it") })

    @Test
    fun hashesAreEqualByTheirBytes() {
        assertEquals(hash(first = 0), hash(first = 0))
        assertEquals(hash(first = 0).hashCode(), hash(first = 0).hashCode())
        assertNotEquals(hash(first = 0), hash(first = 1))
        assertEquals("CertificateHash(000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f)", hash(first = 0).toString())
    }

    @Test
    fun anythingButThirtyTwoBytesIsNoHash() {
        for (size in listOf(0, 20, 31, 33)) {
            val why = CertificateHash.sha256(digest(size)).fold({ fail("made $it") }, { it })
            assertEquals(size.bytes, assertIs<NotACertificateHash>(why).size)
        }
    }
}
