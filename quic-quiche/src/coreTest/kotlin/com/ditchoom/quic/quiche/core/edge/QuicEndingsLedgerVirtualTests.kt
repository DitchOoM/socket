@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * One end told for every connection the observer was told began, over every way a connection ends and both orders of the
 * end and the observer's attach: a listener tells [com.ditchoom.quic.QuicAccepted] and a connect tells
 * [com.ditchoom.quic.QuicConnected] and then attaches the observer, and a connection can be over by then. Each row runs a
 * real core client and server on virtual time, so the order is the test's, not a race's.
 */
class QuicEndingsLedgerVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(2.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private enum class Order { ObservedThenEnded, EndedThenObserved }

    private enum class Ending(
        val happens: suspend CoroutineScope.(VirtualPair, CoreConnection) -> Unit,
    ) {
        PeerClosesImmediately({ pair, _ ->
            pair.client.connection
                .public()
                .close(Shutdown.Immediate)
        }),
        PeerClosesGracefully({ pair, _ ->
            pair.client.connection
                .public()
                .close(Shutdown.Graceful())
        }),
        WeCloseImmediately({ _, served -> served.public().close(Shutdown.Immediate) }),
        WeCloseGracefully({ _, served -> served.public().close(Shutdown.Graceful()) }),
        IdleTimeout({ pair, _ ->
            pair.link.impair(End.Client) { drop(probability = 1.0) }
            pair.link.impair(End.Server) { drop(probability = 1.0) }
        }),
    }

    private class Ledger {
        val seen = ArrayList<Observed>()
        val watch: Watch.On =
            Watch.of(Observer { seen += it }, DrainStart { it.drain() }).let {
                assertIs<Watch.On>(it)
                it
            }

        fun ends(): Int = seen.count { it is QuicEnded }
    }

    @Test
    fun everyEndingToldAtOnceBeforeOrAfterTheObserverAttachesBalancesEachSide() {
        for (ending in Ending.entries) {
            for (order in Order.entries) {
                VirtualPair.with(options) { pair ->
                    val served = pair.accept()
                    val client = pair.client.connection
                    val server = Ledger()
                    val mine = Ledger()

                    fun attach() {
                        served.edge.watch.observe(server.watch, Where.Link("quic#server"), BufferPool.io, TestTimeSource())
                        client.edge.watch.observe(mine.watch, Where.Link("quic#client"), BufferPool.io, TestTimeSource())
                    }
                    if (order == Order.ObservedThenEnded) attach()
                    val happening = launch { ending.happens(this, pair, served) }
                    pair.runUntil(within = 10.seconds) {
                        served.end() is EdgeEnd.Ended && client.end() is EdgeEnd.Ended
                    }
                    happening.join()
                    if (order == Order.EndedThenObserved) attach()
                    assertEquals(1, server.ends(), "$ending/$order: the accepted connection's end, told once")
                    assertEquals(1, mine.ends(), "$ending/$order: the client's end, told once")
                    assertTrue(server.seen.last() is QuicEnded, "$ending/$order: nothing is told after the end")
                }
            }
        }
    }

    @Test
    fun aConnectionNoOneObservedTellsNothingAtItsEnd() =
        VirtualPair.with(options) { pair ->
            val served = pair.accept()
            val quiet = Ledger()
            val closing =
                launch {
                    pair.client.connection
                        .public()
                        .close(Shutdown.Immediate)
                }
            pair.runUntil(within = 10.seconds) { served.end() is EdgeEnd.Ended }
            closing.join()
            assertEquals(0, quiet.ends())
        }
}
