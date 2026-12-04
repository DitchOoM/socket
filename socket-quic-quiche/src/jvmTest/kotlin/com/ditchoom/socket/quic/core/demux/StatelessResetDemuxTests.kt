package com.ditchoom.socket.quic.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.quic.SendTarget
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.initial
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.peer
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.short
import com.ditchoom.socket.quic.core.testing.nativeBytes
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A server's stateless resets (RFC 9000 §10.3) over a scripted quiche and a fake socket. */
class StatelessResetDemuxTests {
    private val key = ResetKey.Shared.drawn()

    /** The token a server holding [key] derives for the id whose halves are [c0] and [c1]. */
    private fun tokenOf(
        c0: Long,
        c1: Long,
        key: ResetKey = this.key,
    ): ByteArray {
        val tokens = ResetTokens(BufferFactory.Default, key, SystemEntropy.shared)
        val out = nativeBytes(ResetTokens.TOKEN_BYTES)
        try {
            tokens.write(c0, c1, out, 0)
            return ByteArray(ResetTokens.TOKEN_BYTES) { out.byteAt(it).toByte() }
        } finally {
            out.free()
            tokens.free()
        }
    }

    @Test
    fun aShortHeaderNamingNoConnectionIsAnsweredWithAShorterResetEndingInItsIdsToken() {
        val rig = ServerRig(key = key)
        rig.io.arrive(short(1L, 2L, size = 40), peer(1))
        rig.pass(0)
        val reset = rig.io.sent.single()
        assertEquals(peer(1), (reset.target as SendTarget.ServerReply).to, "the reset goes to the sender")
        assertEquals(39, reset.bytes.size, "one byte shorter than the 40 it answers")
        assertEquals(0x40, reset.bytes[0].toInt() and 0xC0, "a short header's form and fixed bits")
        assertContentEquals(tokenOf(1L, 2L), reset.bytes.copyOfRange(39 - 16, 39), "the id's token ends it")
        assertEquals(1L, rig.counts.resetsSent)
        assertEquals(1L, rig.counts.droppedUnknown, "the datagram itself reached no connection")
    }

    @Test
    fun aResetIsAtMost64BytesAndADatagramTooShortForAShorterOneIsNotAnswered() {
        val rig = ServerRig(key = key)
        rig.io.arrive(short(3L, 4L, size = 1_200), peer(1))
        rig.io.arrive(short(5L, 6L, size = 21), peer(2))
        rig.io.arrive(short(7L, 8L, size = 22), peer(3))
        rig.pass(0)
        assertEquals(listOf(64, 21), rig.io.sent.map { it.bytes.size }, "21 bytes can carry no shorter reset")
        assertEquals(listOf(peer(1), peer(3)), rig.io.sent.map { (it.target as SendTarget.ServerReply).to })
        assertEquals(3L, rig.counts.droppedUnknown)
    }

    @Test
    fun theTokenAConnectionAdvertisesIsTheOneItsResetCarries() {
        val api = StubQuicheApi()
        val rig = ServerRig(api, key = key)
        rig.io.arrive(initial(Random(1).nextBytes(8)), peer(1))
        rig.pass(0)
        val accepted = rig.accepted.single()
        assertContentEquals(tokenOf(accepted.scid0, accepted.scid1), api.resetTokens.single(), "set on the config before the accept")
    }

    @Test
    fun tokensAreTheKeysAndTheIdsAlone() {
        assertContentEquals(tokenOf(1L, 2L), tokenOf(1L, 2L), "the same key and id, from two servers")
        assertFalse(tokenOf(1L, 2L).contentEquals(tokenOf(1L, 3L)), "another id")
        assertFalse(tokenOf(1L, 2L).contentEquals(tokenOf(1L, 2L, ResetKey.Shared.drawn())), "another key")
        assertFalse(tokenOf(1L, 2L, ResetKey.PerServer).contentEquals(tokenOf(1L, 2L, ResetKey.PerServer)), "each server draws its own")
        assertTrue(ResetKey.Shared.drawn().toString() == "ResetKey.Shared", "a key never prints its words")
    }
}
