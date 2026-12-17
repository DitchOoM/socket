package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.read
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A core endpoint's datagrams start at the 1200 bytes every path carries and grow only as probes are acknowledged, on a
 * real core client and server on one virtual clock over a link that carries nothing above 1280 bytes: a probed client
 * connects and echoes 64 KiB across it, and a configured one, whose first datagrams are larger, is never answered and
 * ends as a handshake timeout at exactly its bound. (The real-socket twin, `CoreDatagramSizeTests`, keeps the wiring.)
 */
class CoreDatagramSizeVirtualTests {
    @Test
    fun aProbedClientEchoesOverALinkOf1280BytesStartingAt1200() =
        VirtualPair.with(coreTestOptions.sizedBy(DatagramSize.Probed), network = { mtu = LINK }) { pair ->
            val echoed = echoOver(pair, pair.accept())
            assertEquals(SIZE, echoed.got, "all of what was sent came back")
            assertEquals((0 until SIZE).sumOf { (it.toByte().toLong() and 0xFF) }, echoed.sum, "byte for byte")
        }

    @Test
    fun aConfiguredClientsDatagramsAboveTheLinkNeverCrossSoNothingIsEchoedInTheBound() =
        VirtualPair.with(coreTestOptions.sizedBy(DatagramSize.Configured), network = { mtu = LINK }) { pair ->
            val echoed = echoOver(pair, null)
            assertEquals(
                0,
                echoed.got,
                "the configured client's datagrams above the link's size never crossed: nothing came back in $BOUND",
            )
            assertTrue(pair.link.counts.lostToMtu > 0, "the datagrams over the link's size were lost: ${pair.link.counts.lostToMtu}")
        }

    /** What came back of [SIZE] bytes echoed, and their sum, after [BOUND] of virtual time or all of it. */
    private class Echoed(
        val got: Int,
        val sum: Long,
        val tookNanos: Long,
    )

    private suspend fun CoroutineScope.echoOver(
        pair: VirtualPair,
        accepted: CoreConnection?,
    ): Echoed {
        val serving =
            launch {
                try {
                    val stream = (accepted ?: pair.server.accept()).acceptStream()
                    while (true) {
                        val buffer = stream.read(1.hours).fold({ it }, { return@launch })
                        stream.writeFully(buffer, 1.hours)
                        buffer.freeIfNeeded()
                    }
                } catch (ended: QuicCloseException) {
                    // the connection ended under the echo
                }
            }
        try {
            val stream = pair.client.connection.openStream()
            launch {
                try {
                    val out =
                        BufferPool.io.allocate(SIZE.bytes).apply {
                            repeat(SIZE) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    stream.writeFully(out, 1.hours)
                    out.freeIfNeeded()
                } catch (ended: QuicCloseException) {
                    // the pair stopped under a write the link never carried
                }
            }
            var sum = 0L
            var got = 0
            launch {
                try {
                    while (got < SIZE) {
                        val chunk =
                            stream.read(1.hours) { buffer ->
                                val n = buffer.remaining()
                                repeat(n) { sum += buffer.readByte().toLong() and 0xFF }
                                n
                            }
                        got += (chunk as ScopedReadResult.Data).value
                    }
                } catch (ended: QuicCloseException) {
                    // the pair stopped under a read nothing answered
                }
            }
            val from = pair.now()
            try {
                pair.runUntil(within = BOUND) { got >= SIZE }
            } catch (notDone: IllegalStateException) {
                // the bound passed with the echo incomplete: what came back is the answer
            }
            return Echoed(got, sum, pair.now() - from)
        } finally {
            serving.cancel()
        }
    }

    private companion object {
        const val LINK = 1280
        const val SIZE = 64 * 1024
        val BOUND = 5.seconds
    }
}
