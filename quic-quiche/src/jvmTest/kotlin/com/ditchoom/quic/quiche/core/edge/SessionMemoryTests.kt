package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.offering
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** The library's ticket store: one use per ticket, newest wins, bounded in age and in servers, and lock-free. */
class SessionMemoryTests {
    private val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
    private val key = QuicSessionKey.of(Host("example.test"), Port(443), options)

    /** An app names the protocols where it connects, not in the options: its key is the one the library asks its cache with. */
    @Test
    fun theKeyAnAppMakesIsTheKeyTheLibraryUses() {
        val asked = ArrayList<QuicSessionKey>()
        val cache =
            object : QuicSessionCache {
                override suspend fun take(server: QuicSessionKey): QuicSessionTicketState {
                    asked += server
                    return QuicSessionTicketState.NotIssued
                }

                override suspend fun keep(
                    server: QuicSessionKey,
                    ticket: QuicSessionTicket,
                ) = Unit

                override suspend fun restore(
                    server: QuicSessionKey,
                    ticket: QuicSessionTicket,
                ) = Unit
            }
        val alpn = Alpn("test", "test/2")
        val ofTheApp = QuicClientOptions.Default.withSessionStore(QuicSessionStore.Supplied(cache))
        // What `connectQuic` hands its engine.
        val clock = HandClock()
        recordedBlocking {
            CacheAsk.of(ofTheApp.offering(alpn), Host("example.test"), Port(443), ClientIdentityLoan.Anonymous, clock).ticket().let { }
        }
        assertEquals(listOf(QuicSessionKey.of(Host("example.test"), Port(443), alpn, ofTheApp)), asked)
    }

    @Test
    fun aTicketIsTakenOnceAndTheNewestReplacesTheOlder() {
        val memory = QuicSessionMemory(Clocks.System)
        memory.keepNow(key, ticket(1))
        memory.keepNow(key, ticket(2))
        assertEquals(QuicSessionTicketState.Issued(ticket(2)), memory.takeNow(key))
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key), "a taken ticket is gone")
    }

    @Test
    fun aTicketHandedBackUnsentIsTakenAgainWithItsAge() {
        val time = TestTimeSource()
        val memory = QuicSessionMemory(time)
        val first = ticket(1)
        memory.keepNow(key, first)
        assertEquals(QuicSessionTicketState.Issued(first), memory.takeNow(key))
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key), "a lent ticket is not taken twice")
        memory.restoreNow(key, first)
        assertEquals(QuicSessionTicketState.Issued(first), memory.takeNow(key), "the unsent ticket came back")
        memory.restoreNow(key, first)
        time += QuicSessionMemory.MAX_AGE + 1.milliseconds
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key), "it came back as old as it was")
    }

    @Test
    fun aTicketHandedBackAfterANewerWasKeptIsDropped() {
        val memory = QuicSessionMemory(Clocks.System)
        val first = ticket(1)
        memory.keepNow(key, first)
        memory.takeNow(key)
        memory.keepNow(key, ticket(2))
        memory.restoreNow(key, first)
        assertEquals(QuicSessionTicketState.Issued(ticket(2)), memory.takeNow(key))
        memory.restoreNow(key, ticket(2).let { QuicSessionTicket.restore(it.serialized(), it.protocol) })
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key), "only the very ticket lent goes back")
    }

    @Test
    fun aTicketPastItsAgeIsDroppedNotTaken() {
        val time = TestTimeSource()
        val memory = QuicSessionMemory(time)
        memory.keepNow(key, ticket(1))
        time += QuicSessionMemory.MAX_AGE + 1.milliseconds
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key))
        time += -QuicSessionMemory.MAX_AGE
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key), "the expired ticket was dropped")
    }

    @Test
    fun aKeyIsTheServerItsProtocolsAndHowItsCertificateIsChecked() {
        assertEquals(
            key,
            QuicSessionKey.of(
                Host("example.test"),
                Port(443),
                options.withIdleTimeout((IdleTimeout.After.of(1.minutes) as IdleTimeout.After.Made.Ok).timeout),
            ),
        )
        assertNotEquals(key, QuicSessionKey.of(Host("example.test"), Port(8443), options))
        assertNotEquals(key, QuicSessionKey.of(Host("other.test"), Port(443), options))
        assertNotEquals(
            key,
            QuicSessionKey.of(Host("example.test"), Port(443), options.withApplicationProtocols(listOf(ApplicationProtocol("h3")))),
        )
        // Resuming skips the certificate: a ticket from an unchecked connection is not one a checked connection offers.
        assertNotEquals(key, QuicSessionKey.of(Host("example.test"), Port(443), options.withCertificateCheck(QuicCertificateCheck.Skipped)))
        val memory = QuicSessionMemory(Clocks.System)
        memory.keepNow(
            QuicSessionKey.of(Host("example.test"), Port(443), options.withCertificateCheck(QuicCertificateCheck.Skipped)),
            ticket(1),
        )
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(key))
    }

    @Test
    fun theLeastRecentlyKeptServerLeavesWhenTheMemoryIsFull() {
        val memory = QuicSessionMemory(Clocks.System)
        val keys = List(QuicSessionMemory.SERVERS + 1) { QuicSessionKey.of(Host("s$it.test"), Port(443), options) }
        keys.forEachIndexed { i, k -> memory.keepNow(k, ticket(i)) }
        assertEquals(QuicSessionTicketState.NotIssued, memory.takeNow(keys.first()))
        assertEquals(QuicSessionTicketState.Issued(ticket(keys.size - 1)), memory.takeNow(keys.last()))
    }

    @Test
    fun ofManyThreadsTakingOneTicketExactlyOneGetsIt() {
        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            repeat(ROUNDS) { round ->
                val memory = QuicSessionMemory(Clocks.System)
                memory.keepNow(key, ticket(round))
                val start = CountDownLatch(1)
                val done = CountDownLatch(THREADS)
                val got = AtomicInteger()
                repeat(THREADS) {
                    pool.execute {
                        start.await()
                        if (memory.takeNow(key) is QuicSessionTicketState.Issued) got.incrementAndGet()
                        // Keeps racing takes: a keep never resurrects a taken ticket.
                        memory.keepNow(QuicSessionKey.of(Host("t$it.test"), Port(443), options), ticket(it))
                        done.countDown()
                    }
                }
                start.countDown()
                done.await(10, TimeUnit.SECONDS)
                assertEquals(1, got.get(), "round $round")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun ticket(n: Int): QuicSessionTicket {
        val bytes = BufferFactory.managed().allocate(4.bytes)
        bytes.writeInt(n)
        bytes.resetForRead()
        return QuicSessionTicket.restore(bytes, ApplicationProtocol("test"))
    }

    private companion object {
        const val THREADS = 8
        const val ROUNDS = 200
    }
}
