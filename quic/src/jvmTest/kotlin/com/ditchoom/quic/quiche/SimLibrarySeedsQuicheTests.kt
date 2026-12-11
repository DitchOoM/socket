package com.ditchoom.quic.quiche

import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.sim.QuicheRandomPin
import com.ditchoom.transport.ApplicationProtocol
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The simulation library's pin decides quiche's own draws, on the library the engine's binding loaded: a client
 * draws the destination connection id of its first Initial itself, and it is in the clear in the long header. Runs
 * in `jvmSimTest`; the same draws on the published library are the release guards' subject.
 */
class SimLibrarySeedsQuicheTests {
    private val api = loadQuicheApi()
    private val pin: QuicheRandomPin = jvmSimRandomPin()

    @Test
    fun aPinnedStateDecidesTheIdQuicheDraws() {
        assertEquals(firstDestinationId(Draws.Pinned(SEED)), firstDestinationId(Draws.Pinned(SEED)), "one state, two ids")
        assertNotEquals(firstDestinationId(Draws.Pinned(SEED)), firstDestinationId(Draws.Pinned(SEED + 1)), "two states, one id")
    }

    @Test
    fun aReleasedPinLeavesQuicheOnItsOwnSource() {
        firstDestinationId(Draws.Pinned(SEED))
        assertNotEquals(firstDestinationId(Draws.Own), firstDestinationId(Draws.Own), "two unpinned draws were the same id")
    }

    private sealed interface Draws {
        class Pinned(
            val state: Long,
        ) : Draws

        object Own : Draws
    }

    /** The destination connection id of the first Initial a fresh client sends, as hex. */
    private fun firstDestinationId(draws: Draws): String {
        val factory = BufferFactory.network()
        val config = api.configNew(QUICHE_V1)
        val alpn = encodeAlpnList(listOf(ApplicationProtocol("test")), factory)
        api.configSetApplicationProtos(config, alpn.nativeMemoryAccess!!.nativeAddress, alpn.remaining())
        alpn.freeNativeMemory()
        val serverName = "localhost"
        val name = factory.allocate((serverName.length + 1).bytes)
        name.writeString(serverName)
        name.writeByte(0)
        name.resetForRead()
        val scid = testScid(factory, Random(1))
        val peer = InetSocketAddress("127.0.0.1", 4433).toNativeSockAddr(factory)
        val local = InetSocketAddress("127.0.0.1", 55555).toNativeSockAddr(factory)
        val sendInfo = api.sendInfoNew()
        val out = factory.allocate(DATAGRAM.bytes)
        when (draws) {
            is Draws.Pinned -> pin.setThreadRandomState(draws.state)
            Draws.Own -> Unit
        }
        try {
            val conn =
                api.connect(
                    name.nativeMemoryAccess!!.nativeAddress,
                    serverName.length,
                    scid.nativeMemoryAccess!!.nativeAddress,
                    QUIC_ISSUED_CONN_ID_LEN,
                    local.address,
                    local.length,
                    peer.address,
                    peer.length,
                    config,
                )
            try {
                val sent = api.connSend(conn, out.nativeMemoryAccess!!.nativeAddress, DATAGRAM, sendInfo)
                // Long header: flags, version (4), destination id length, destination id.
                val length = out.get(DCID_LENGTH_AT).toInt() and 0xFF
                assertTrue(sent > DCID_LENGTH_AT + length && length > 0, "no Initial to read an id from: sent $sent")
                return (0 until length).joinToString("") { "%02x".format(out.get(DCID_LENGTH_AT + 1 + it)) }
            } finally {
                api.connFree(conn)
            }
        } finally {
            pin.clearThreadRandomState()
            api.configFree(config)
            api.sendInfoFree(sendInfo)
            out.freeNativeMemory()
            name.freeNativeMemory()
            scid.freeNativeMemory()
            peer.free()
            local.free()
        }
    }

    private companion object {
        const val QUICHE_V1 = 0x00000001
        const val DATAGRAM = 1350
        const val DCID_LENGTH_AT = 5
        const val SEED = 0x5eed0017L
    }
}
