package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A key cache made for one sender only ever misses when the sender changes: it never answers with another sender's key. */
@OptIn(InternalIoApi::class)
class PeerKeysOneSenderTests {
    @Test
    fun aSenderThatChangesUnderTheCacheIsAnsweredWithItsOwnKeyEachTime() {
        val keys = PeerKeys(1)
        val first = keys.of(PeerFamily.V4, 4433, 0L, 0x7F000001L, 0)
        // The same bits again: the cached key itself.
        assertSame(first, keys.of(PeerFamily.V4, 4433, 0L, 0x7F000001L, 0))

        // The server moved: another port, another address, another family and another scope, one after the other and back again.
        val moves =
            listOf(
                Sender(PeerFamily.V4, 4434, 0L, 0x7F000001L, 0),
                Sender(PeerFamily.V4, 4433, 0L, 0x7F000002L, 0),
                Sender(PeerFamily.V6, 4433, 1L, 2L, 0),
                Sender(PeerFamily.V6, 4433, 1L, 2L, 7),
                Sender(PeerFamily.V4, 4433, 0L, 0x7F000001L, 0),
            )
        repeat(3) {
            for (s in moves) {
                val key = keys.of(s.family, s.port, s.hi, s.lo, s.scope)
                assertEquals(s.family, key.family)
                assertEquals(s.port, key.port)
                assertEquals(s.lo, key.lo)
                if (s.family == PeerFamily.V6) {
                    assertEquals(s.hi, key.hi)
                    assertEquals(s.scope, key.scope)
                }
            }
        }
    }

    private class Sender(
        val family: PeerFamily,
        val port: Int,
        val hi: Long,
        val lo: Long,
        val scope: Int,
    )
}
