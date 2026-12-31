package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection the server offered has one owner: its queue, or the accept that returned with it. An accept that is cancelled after a connection
 * woke it and before it ran has none, so the connection stays open and is the next accept's. The acceptors run on a dispatcher that does nothing
 * until the test says so: that is the order.
 */
class CancelledAcceptKeepsTheConnectionTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /** Runs nothing until it is told. The pair is on one thread, and so is this. */
    private class ByHand : CoroutineDispatcher() {
        private val steps = ArrayDeque<Runnable>()

        val waiting: Int get() = steps.size

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            steps += block
        }

        fun all() {
            while (steps.isNotEmpty()) steps.removeFirst().run()
        }
    }

    /** [first] waits, a client connects, and [first] is cancelled as it is woken; then [second] accepts, whose answer [check] looks at. */
    private fun <T> cancelledAsItIsWoken(
        first: suspend CoroutineScope.(CoreServer) -> Unit,
        second: suspend (CoreServer) -> T,
        check: suspend (T) -> Unit,
    ) = VirtualPair.with(options, start = PairStart.Started) { pair ->
        val lane = ByHand()
        val waits = async(lane) { first(pair.server) }
        lane.all()
        pair.runUntil { lane.waiting == 1 }
        waits.cancel()
        lane.all()
        val next = async(lane) { second(pair.server) }
        lane.all()
        try {
            pair.runFor(1.seconds)
            lane.all()
            assertTrue(next.isCompleted, "the connection was lost with the accept that was cancelled")
            check(next.await())
            assertEquals<EdgeEnd>(EdgeEnd.Open, pair.client.connection.end(), "the client's connection was closed")
        } finally {
            next.cancel()
            lane.all()
        }
    }

    @Test
    fun theListenersNextAcceptHasIt() =
        cancelledAsItIsWoken({
            CoreListener(it, Serves.Confirmed).accept(Deadline.UntilClosed)
        }, { CoreListener(it, Serves.Confirmed).accept(Deadline.UntilClosed) }) { assertIs<QuicAccept.Accepted<*>>(it) }

    @Test
    fun theServersNextAcceptHasIt() =
        cancelledAsItIsWoken({ it.accept() }, { it.accept() }) { assertEquals<EdgeEnd>(EdgeEnd.Open, it.end()) }

    /** A serve whose owner ended as the connection came: it runs no handler, and closes no connection it was not given. */
    @Test
    fun anAcceptAfterACancelledServeHasIt() =
        cancelledAsItIsWoken({
            CoreListener(it, Serves.Confirmed).serve {
            }
        }, { CoreListener(it, Serves.Confirmed).accept(Deadline.UntilClosed) }) { assertIs<QuicAccept.Accepted<*>>(it) }
}
