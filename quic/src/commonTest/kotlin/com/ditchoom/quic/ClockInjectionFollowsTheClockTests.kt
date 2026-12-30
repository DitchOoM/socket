@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.io.MonotonicClock
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.quic.trust.PeerCertificateValidity
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * The ticket store and the certificate minter read the clocks they were handed, not the machine's: a ticket ages as the
 * injected clock moves and a certificate starts one hour before the injected calendar's now. Red before: both read
 * the process's own clocks, so neither test could move them.
 */
class ClockInjectionFollowsTheClockTests {
    private val key =
        QuicSessionKey.of(
            Host("example.test"),
            Port(443),
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test"))),
        )

    private fun ticket(): QuicSessionTicket {
        val bytes = BufferFactory.managed().allocate(4.bytes)
        bytes.writeInt(1)
        bytes.resetForRead()
        return QuicSessionTicket.restore(bytes, ApplicationProtocol("test"))
    }

    @Test
    fun aTicketAgesOnTheInjectedClockAndNotTheMachines() =
        recordedTest {
            val clock = StepClock()
            val memory = QuicSessionMemory(Clocks(clock, FixedWall(Instant.parse("2031-03-04T05:06:07Z"))))
            val kept = ticket()
            memory.keep(key, kept)
            // A virtual week costs no real time; the machine's clock has moved a few milliseconds at most.
            clock.advance(QuicSessionMemory.MAX_AGE - 1.hours)
            assertEquals(QuicSessionTicketState.Issued(kept), memory.take(key), "a ticket just inside the limit on the clock is offered")
            memory.restore(key, kept)
            clock.advance(2.hours)
            assertEquals(QuicSessionTicketState.NotIssued, memory.take(key), "past the limit on the clock, no real time having passed")
        }

    @Test
    fun aCertificateStartsAnHourBeforeTheInjectedCalendarsNow() =
        recordedTest {
            val now = Instant.parse("2031-03-04T05:06:07Z")
            val clocks = Clocks(MonotonicClock, FixedWall(now))
            val certificate =
                PeerCertificateSupport
                    .Available(
                        PeerCertificateKnownAnswerTests.FixedBackend(),
                        clocks,
                    ).mint(PeerCertificateValidity.Maximum)
            assertEquals(Instant.parse("2031-03-04T04:06:07Z"), certificate.notBefore)
            assertEquals(Instant.parse("2031-03-18T04:06:07Z"), certificate.notAfter)
            assertEquals(14.days, PeerCertificateValidity.Maximum.duration)
        }

    /** A monotonic clock that moves only when a test says so. */
    private class StepClock : Clock {
        private var now = 0L

        fun advance(by: Duration) {
            now += by.inWholeNanoseconds
        }

        override fun now(): Nanos = Nanos(now)

        override suspend fun sleepUntil(time: Nanos) = error("the tests never wait on this clock")
    }

    private class FixedWall(
        private val at: Instant,
    ) : kotlin.time.Clock {
        override fun now(): Instant = at
    }
}
