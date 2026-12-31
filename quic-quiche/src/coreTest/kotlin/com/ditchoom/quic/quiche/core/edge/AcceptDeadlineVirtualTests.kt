package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An accept waits as long as it says, on virtual time: what is there is taken, the deadline answers, and no connection is lost to it. */
class AcceptDeadlineVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout(assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(30.seconds)).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)

    private fun withListener(body: suspend CoroutineScope.(VirtualPair, CoreListener<CoreQuicConnection>) -> Unit) =
        VirtualPair.with(options) { pair ->
            body(pair, CoreListener(pair.server, Serves.Confirmed))
        }

    /** Exhaustive, with no `else`: a case that comes or goes stops this from compiling. */
    private fun name(answer: QuicAccept<QuicConnection>): String =
        when (answer) {
            is QuicAccept.Accepted -> "a connection"
            QuicAccept.DeadlinePassed -> "too late"
            QuicAccept.StoppedAccepting -> "stopped"
        }

    @Test
    fun aConnectionThatWaitsIsTakenWithNoWaitAtAll() =
        withListener { _, listener ->
            assertEquals("a connection", name(listener.accept(Deadline.Within(Duration.ZERO))))
            assertEquals("too late", name(listener.accept(Deadline.Within(Duration.ZERO))), "there was one")
        }

    @Test
    fun theDeadlineAnswersAndTheNextAcceptHasTheConnectionThatCameLater() =
        withListener { pair, listener ->
            assertIs<QuicAccept.Accepted<*>>(listener.accept(Deadline.UntilClosed))
            val began = pair.now()
            val late = async { listener.accept(Deadline.Within(1.seconds)) }
            pair.runFor(999.milliseconds)
            assertFalse(late.isCompleted, "it answered before its time")
            pair.runUntil(within = 1.seconds) { late.isCompleted }
            assertSame(QuicAccept.DeadlinePassed, late.await())
            assertTrue(pair.now() - began >= 1.seconds.inWholeNanoseconds)

            val next = pair.reconnect(options)
            val taken = async { listener.accept(Deadline.Within(1.seconds)) }
            pair.runUntil { taken.isCompleted }
            assertEquals("a connection", name(taken.await()))
            assertIs<EdgeEnd.Open>(next.connection.end())
        }

    /** One limit over the whole call: a connection that ended before it was taken gives the wait no new start. */
    @Test
    fun aConnectionThatEndedInTheLineGivesNoNewWait() =
        withListener { pair, listener ->
            assertIs<QuicAccept.Accepted<*>>(listener.accept(Deadline.UntilClosed))
            val answer = async { listener.accept(Deadline.Within(2.seconds)) }
            pair.runFor(1.seconds)
            val gone = pair.reconnect(options)
            gone.connection.closeNow(QuicError.NoError)
            pair.runFor(3.seconds)
            assertTrue(answer.isCompleted, "the wait began anew")
        }

    @Test
    fun aServerThatStoppedSaysSoToWhoWaits() =
        withListener { pair, listener ->
            assertIs<QuicAccept.Accepted<*>>(listener.accept(Deadline.UntilClosed))
            val waiting = async { listener.accept(Deadline.Within(10.seconds)) }
            pair.runFor(100.milliseconds)
            val stopping = launch { listener.stopAccepting() }
            pair.runUntil(within = 1.seconds) { stopping.isCompleted && waiting.isCompleted }
            assertEquals("stopped", name(waiting.await()))
            assertEquals("stopped", name(listener.accept(Deadline.UntilClosed)))
        }

    /** The connection's type is its server's: what a server that refuses 0-RTT hands out has no early accept, at run time either. */
    @Test
    fun aConnectionIsAnEarlyOneOnlyFromAServerThatAcceptsEarlyData() {
        withListener { _, listener ->
            assertFalse(assertIs<QuicAccept.Accepted<*>>(listener.accept(Deadline.UntilClosed)).connection is EarlyQuicConnection)
        }
        VirtualPair.with(options) { pair ->
            val early = CoreListener(pair.server, Serves.Early).accept(Deadline.UntilClosed)
            assertIs<EarlyQuicConnection>(assertIs<QuicAccept.Accepted<*>>(early).connection)
        }
    }
}
