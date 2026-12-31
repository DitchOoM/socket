@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicSessionCacheFailed
import com.ditchoom.quic.SessionCacheCall
import com.ditchoom.quic.SessionCacheFault
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a connect gets of the app's own ticket cache, however the cache behaves. The clock is moved by hand: a cache that never answers is never waited
 * out in real time, and one that answers is never raced.
 */
class CacheAskTests {
    private val clock = HandClock()

    /** Answers a take when the test says so, and writes down what it is given. */
    private class Cache(
        private val taken: suspend () -> QuicSessionTicketState,
    ) : QuicSessionCache {
        val takes = Channel<Unit>(Channel.UNLIMITED)
        val restored = Channel<QuicSessionTicket>(Channel.UNLIMITED)

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState {
            takes.send(Unit)
            return taken()
        }

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = error("nothing is kept here")

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = restored.send(ticket)
    }

    private val ticket =
        QuicSessionTicket.restore(
            BufferFactory.managed().allocate(1.bytes).apply {
                writeByte(1)
                resetForRead()
            },
            ApplicationProtocol("test"),
        )

    /** What the connect's observer is told, as each fact arrives. */
    private val told = ArrayList<QuicSessionCacheFailed>()
    private val watch = Watch.of(Observer { if (it is QuicSessionCacheFailed) told += it }, DrainStart { it.drain() })

    private fun asked(
        cache: QuicSessionCache,
        resumption: QuicResumption = QuicResumption.None,
    ): CacheAsk =
        CacheAsk.of(
            QuicClientOptions.Default.withSessionStore(QuicSessionStore.Supplied(cache)).withResumption(resumption),
            Host("server.example"),
            Port(443),
            ClientIdentityLoan.Anonymous,
            clock,
            CacheTold(watch, Where.Link("quic")),
        )

    private fun assertTicket(state: QuicSessionTicketState) =
        assertEquals<QuicSessionTicketState>(QuicSessionTicketState.Issued(ticket), state)

    @Test
    fun theConnectOffersTheTicketItsCacheHad() =
        recordedBlocking { assertTicket(asked(Cache { QuicSessionTicketState.Issued(ticket) }).ticket()) }

    @Test
    fun aCacheWithNoneAnswersAtOnce() =
        recordedBlocking { assertSame(QuicSessionTicketState.NotIssued, asked(Cache { QuicSessionTicketState.NotIssued }).ticket()) }

    /** The clock never moves: a wait for the throw's time to pass would hang. */
    @Test
    fun aCacheThatThrowsIsACacheWithNone() =
        recordedBlocking {
            assertSame(
                QuicSessionTicketState.NotIssued,
                asked(Cache { throw IllegalStateException("the disk is gone") }).ticket(),
            )
        }

    @Test
    fun aCacheThatThrowsIsToldToTheObserver() =
        recordedBlocking {
            val cache = Cache { throw IllegalStateException("the disk is gone") }
            val ask = asked(cache)
            ask.ticket()
            ask.over.join()
            val fact = told.single()
            assertEquals(SessionCacheCall.Take, fact.call)
            assertEquals("the disk is gone", assertIs<SessionCacheFault.Threw>(fact.why).cause.message)
        }

    @Test
    fun aCacheThatNeverAnswersIsToldToTheObserverAfterItsWait() =
        recordedBlocking {
            val cache = Cache { CompletableDeferred<QuicSessionTicketState>().await() }
            val ask = asked(cache)
            cache.takes.receive()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { ask.ticket() }
            clock.awaitAnySleeping()
            clock.advance(49.milliseconds)
            assertEquals(0, told.size, "it is told only once the wait is over")
            clock.advance(1.milliseconds)
            assertSame(QuicSessionTicketState.NotIssued, waiting.await())
            val fact = told.single()
            assertEquals(SessionCacheCall.Take, fact.call)
            assertEquals(SessionCacheFault.TooSlow(50.milliseconds), fact.why)
        }

    @Test
    fun aSlowCacheHoldsTheConnectUpForItsWaitAndHasItsLateTicketBack() =
        recordedBlocking {
            val gate = CompletableDeferred<Unit>()
            val cache =
                Cache {
                    gate.await()
                    QuicSessionTicketState.Issued(ticket)
                }
            val ask = asked(cache)
            cache.takes.receive()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { ask.ticket() }
            clock.awaitAnySleeping()
            clock.advance(49.milliseconds)
            assertFalse(waiting.isCompleted, "it gave up before its time")
            clock.advance(1.milliseconds)
            assertSame(QuicSessionTicketState.NotIssued, waiting.await())
            gate.complete(Unit)
            assertSame(ticket, cache.restored.receive())
        }

    /** The wait counts from the ask: what the connect's own setup took of it is not waited again. */
    @Test
    fun aConnectWhoseSetupTookLongerWaitsForNothing() =
        recordedBlocking {
            val ask = asked(Cache { CompletableDeferred<QuicSessionTicketState>().await() })
            clock.advance(50.milliseconds)
            assertSame(QuicSessionTicketState.NotIssued, ask.ticket())
        }

    @Test
    fun aConnectThatEndedBeforeItTookTheTicketGivesItBack() =
        recordedBlocking {
            val cache = Cache { QuicSessionTicketState.Issued(ticket) }
            val ask = asked(cache)
            cache.takes.receive()
            ask.close()
            assertSame(ticket, cache.restored.receive())
        }

    /** A ticket that was taken is the connection's: closing the ask gives nothing back. */
    @Test
    fun aTicketTheConnectionTookIsNotGivenBack() =
        recordedBlocking {
            val cache = Cache { QuicSessionTicketState.Issued(ticket) }
            val ask = asked(cache)
            assertTicket(ask.ticket())
            ask.close()
            assertSame(QuicSessionTicketState.NotIssued, ask.ticket())
            assertEquals(true, cache.restored.tryReceive().isFailure)
        }

    /** What the connection tells its cache later waits for the ask, a late ticket's return included: a slow take never takes the new ticket. */
    @Test
    fun theAskIsOverOnceTheLateTicketIsBack() =
        recordedBlocking {
            val gate = CompletableDeferred<Unit>()
            val cache =
                Cache {
                    gate.await()
                    QuicSessionTicketState.Issued(ticket)
                }
            val ask = asked(cache)
            ask.close()
            assertFalse(ask.over.isCompleted)
            gate.complete(Unit)
            ask.over.join()
            assertSame(ticket, cache.restored.tryReceive().getOrNull())
        }

    /** The kept ticket is spent beside the app's own, and nothing waits for the cache. */
    @Test
    fun aConnectWithATicketOfItsOwnTakesTheKeptOneOutAndWaitsForNothing() =
        recordedBlocking {
            val cache = Cache { CompletableDeferred<QuicSessionTicketState>().await() }
            val ask = asked(cache, QuicResumption.Resume(ticket))
            assertSame(QuicSessionTicketState.NotIssued, ask.ticket())
            cache.takes.receive()
        }
}
