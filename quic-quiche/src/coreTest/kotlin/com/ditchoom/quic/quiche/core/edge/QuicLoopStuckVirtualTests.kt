@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopStands
import com.ditchoom.io.TurnPart
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicLoopStuck
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** QUIC's loop is held on purpose by an item of work, and looked at while it is: the connection's observer is told, once. */
class QuicLoopStuckVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)

    private val seen = ArrayList<Observed>()
    private val at = Where.Link("quic#1")

    private fun watched(): Watch.On = assertIs<Watch.On>(Watch.of(Observer { seen += it }, DrainStart { it.drain() }))

    private class Holds(
        private val meanwhile: () -> Unit,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) = meanwhile()

        override fun gone(end: ConnEnd) = Unit
    }

    private fun stuck(): List<QuicLoopStuck> = seen.filterIsInstance<QuicLoopStuck>()

    @Test
    fun aLoopThatAnItemHoldsIsToldToItsConnectionOnceAndAnIdleOneIsNot() {
        VirtualPair.with(options) { pair ->
            pair.accept().hearsOfItsLoop(watched(), at)
            pair.runFor(100.milliseconds)
            repeat(LOOKS) { pair.clock.looks.look() }
            assertEquals(emptyList(), stuck(), "the loop has slept and owes nothing")
            pair.server.loop.port
                .submit(Holds { repeat(LOOKS) { pair.clock.looks.look() } })
            pair.runFor(1.milliseconds)
            val fact = stuck().single()
            assertEquals(Level.Problem, fact.level)
            assertEquals(at, fact.at)
            assertEquals(LoopDebt.Turn, fact.report.owes.first)
            assertEquals(TurnPart.Work, assertIs<LoopStands.InTurn>(fact.report.stands).part)
            assertTrue("work-taken" in fact.toString(), "$fact")
        }
    }

    private companion object {
        const val LOOKS = 5
    }
}
