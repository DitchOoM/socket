package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.SelectorDatagramRelay
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Every connection id a core client and a core server issue is [QUIC_ISSUED_CONN_ID_LEN] (16) bytes on the wire, read
 * off the datagrams themselves, and the server still routes the connection by them through a handshake, short-header
 * data and a NAT rebind. Not 20: Wireshark links a migrated 4-tuple to its connection only when a first lookup, which
 * assumes a 20-byte id, misses, so a 20-byte server id leaves a rebind's packets undecrypted in a capture.
 */
class CoreIssuedIdLengthTests {
    /** One relayed datagram's bytes, and whether it was sent before the rebind. */
    private class Seen(
        val bytes: ByteArray,
        val beforeRebind: Boolean,
    )

    @Test
    fun bothEndsIssueSixteenByteIdsAndTheServerRoutesByThemAcrossARebind() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreIssuedIdLengthTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val rebound = AtomicBoolean(false)
                    val toServer = CopyOnWriteArrayList<Seen>()
                    val toClient = CopyOnWriteArrayList<Seen>()
                    lateinit var relay: SelectorDatagramRelay
                    relay =
                        SelectorDatagramRelay(
                            serverPort = server.port,
                            maxDatagram = MAX_DATAGRAM,
                            onClientToServer = { buf, _ ->
                                toServer += Seen(buf.copyRemaining(), beforeRebind = !rebound.get())
                                relay.writeToServer(buf)
                            },
                            onServerToClient = { buf, _ ->
                                toClient += Seen(buf.copyRemaining(), beforeRebind = !rebound.get())
                                relay.writeToClient(buf)
                            },
                        )
                    relay.start()
                    try {
                        val client = connectCore(realClock, relay.proxyPort, loops = realClock.loops)
                        val stream = client.connection.openStream()
                        val before = Random(1).nextBytes(ECHO_BYTES)
                        assertContentEquals(before, echoOver(stream, before))
                        rebound.set(true)
                        relay.rebindUpstream()
                        val after = Random(2).nextBytes(ECHO_BYTES)
                        assertContentEquals(after, echoOver(stream, after), "the server lost the connection after the rebind")
                        client.connection.close(QuicError.NoError)
                    } finally {
                        relay.close()
                    }

                    // The server's id: the source id of every long-header packet it sent.
                    val serverIds = toClient.mapNotNull { longHeaderScid(it.bytes) }.distinctBy { it.toList() }
                    assertTrue(serverIds.isNotEmpty(), "the server sent no long-header packet")
                    serverIds.forEach { assertEquals(QUIC_ISSUED_CONN_ID_LEN, it.size, "the server's id on the wire is ${it.size} bytes") }
                    assertEquals(1, serverIds.size, "the server named more than one id in its long headers")
                    val serverId = serverIds.single()

                    val clientIds = toServer.mapNotNull { longHeaderScid(it.bytes) }.distinctBy { it.toList() }
                    assertTrue(clientIds.isNotEmpty(), "the client sent no long-header packet")
                    clientIds.forEach { assertEquals(QUIC_ISSUED_CONN_ID_LEN, it.size, "the client's id on the wire is ${it.size} bytes") }

                    // Short-header packets before the rebind lead with the id the server issued; the echo coming back
                    // says the server routed them, and routed those after the rebind too.
                    val shortBefore = toServer.filter { it.beforeRebind && isShortHeader(it.bytes) }
                    assertTrue(shortBefore.isNotEmpty(), "no short-header packet reached the server before the rebind")
                    shortBefore.forEach {
                        assertContentEquals(
                            serverId,
                            it.bytes.copyOfRange(1, 1 + serverId.size),
                            "a short header did not lead with the server's id",
                        )
                    }
                    assertTrue(toServer.any { !it.beforeRebind && isShortHeader(it.bytes) }, "no short-header packet after the rebind")
                }
            }
        }

    private fun ByteBuffer.copyRemaining(): ByteArray {
        val out = ByteArray(remaining())
        duplicate().get(out)
        return out
    }

    private fun isShortHeader(d: ByteArray): Boolean = d.isNotEmpty() && (d[0].toInt() and 0x80) == 0

    /** The source id of a version-1 long header (RFC 9000 §17.2); null for a short header or anything else. */
    private fun longHeaderScid(d: ByteArray): ByteArray? {
        if (d.size < 7 || (d[0].toInt() and 0x80) == 0) return null
        val version = (1..4).fold(0) { acc, i -> (acc shl 8) or (d[i].toInt() and 0xFF) }
        if (version != 1) return null
        val scidLenAt = 6 + (d[5].toInt() and 0xFF)
        if (scidLenAt >= d.size) return null
        val scidLen = d[scidLenAt].toInt() and 0xFF
        if (scidLenAt + 1 + scidLen > d.size) return null
        return d.copyOfRange(scidLenAt + 1, scidLenAt + 1 + scidLen)
    }

    private companion object {
        const val MAX_DATAGRAM = 2048
        const val ECHO_BYTES = 600
    }
}
