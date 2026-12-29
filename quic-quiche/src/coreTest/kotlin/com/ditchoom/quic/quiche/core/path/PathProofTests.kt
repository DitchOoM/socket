package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.activePathProbesOf
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A client that is heard and never acknowledged: only what quiche counts as acknowledged is a sign that its own direction works. */
class PathProofTests {
    private class Facts : PathFacts by ClientMachineTests.Rig() {
        var acked = 0L
        var reads = 0

        override fun activeProbes() = ActiveProbes(activePathProbesOf(0L, 0L))

        var roundTrip = 60 * MS

        override fun activeRttNanos() = roundTrip

        override fun ackedBytes(): Long {
            reads++
            return acked
        }
    }

    private val facts = Facts()
    private val silence = PathSilence(facts, SilenceRule(Silence.On, Span(30 * SECOND), PathNewsCell(), AS_MEANT)).also { it.baseline() }
    private var data = 0L

    /** At [at] the client writes, and a datagram comes that brings [acked] more bytes acknowledged. */
    private fun turn(
        at: Long,
        acked: Long,
        acks: Acks = Acks.OfThePath,
    ) {
        val now = Nanos(at)
        silence.answered(now)
        facts.acked += acked
        silence.read(acks)
        silence.handed(now, ++data, pings = 0L)
        silence.verdict(now)
        silence.unreached(now, acks)
    }

    private fun turns(
        from: Long,
        until: Long,
        acked: Long,
        acks: Acks = Acks.OfThePath,
    ) {
        for (at in from until until step 100 * MS) turn(at, acked, acks)
    }

    @Test
    fun aPathThatBringsAndAcknowledgesNothingIsSilentAfterTwiceTheUsualTime() {
        turns(SECOND, 5 * SECOND, acked = 100)
        turns(5 * SECOND, 12_900 * MS, acked = 0)
        assertIs<PathNews.Answering>(silence.now())
        turns(12_900 * MS, 14 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now(), "what comes was taken for a sign that our own direction works")
        turns(14 * SECOND, 20 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now())
        turn(20 * SECOND, acked = 100)
        assertIs<PathNews.Answering>(silence.now(), "an acknowledgement is the sign")
    }

    /** Eight seconds are less than one round trip here: the path has two, and the next port on that network as well, until it has a measure of its own. */
    @Test
    fun aPathThatTakesLongHasTwoRoundTripsAndSoHasTheNextOne() {
        facts.roundTrip = 10 * SECOND
        turns(SECOND, 5 * SECOND, acked = 100)
        turns(5 * SECOND, 23 * SECOND, acked = 0)
        assertIs<PathNews.Answering>(silence.now())
        turns(23 * SECOND, 26 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now())
        silence.newPath(Nanos(26 * SECOND))
        facts.roundTrip = 60 * MS
        turns(26 * SECOND, 44 * SECOND, acked = 0)
        assertIs<PathNews.Answering>(silence.now(), "the new port was judged as if the network were a fast one")
        turns(44 * SECOND, 56 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now())
    }

    /** One write a minute, each acknowledged: the time between them is no doubt. */
    @Test
    fun aClientThatWritesRarelyIsNotDoubted() {
        for (minute in 1L..10L) {
            silence.handed(Nanos(minute * 60 * SECOND), ++data, pings = 0L)
            silence.unreached(Nanos(minute * 60 * SECOND), Acks.OfThePath)
            assertIs<PathNews.Answering>(silence.now())
            silence.answered(Nanos(minute * 60 * SECOND + 60 * MS))
            facts.acked += 40
            silence.read(Acks.OfThePath)
        }
    }

    /** A client that only reads sends nothing that is acknowledged. */
    @Test
    fun aClientThatOnlyReadsIsNotDoubted() {
        for (at in SECOND until 60 * SECOND step 100 * MS) {
            silence.answered(Nanos(at))
            silence.read(Acks.OfThePath)
            silence.unreached(Nanos(at), Acks.OfThePath)
        }
        assertIs<PathNews.Answering>(silence.now())
        assertEquals(0, facts.reads)
    }

    /** While a second path is asked, nobody knows for which path an acknowledgement is: none is a sign, and none is missed. */
    @Test
    fun whatIsAcknowledgedBesideASecondPathSaysNothing() {
        turns(SECOND, 20 * SECOND, acked = 0, acks = Acks.OfAnyPath)
        assertIs<PathNews.Answering>(silence.now())
        turns(20 * SECOND, 29 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now())
        turns(29 * SECOND, 35 * SECOND, acked = 100, acks = Acks.OfAnyPath)
        assertIs<PathNews.Silent>(silence.now(), "the second path's answer spoke for the first")
    }

    /** Its acknowledgements come late, and by then others are asked: the round trip is the path's own, so it says whose they are. */
    @Test
    fun aPathGivenUpIsTakenBackByItsOwnAcknowledgementWhileOthersAreAsked() {
        turns(SECOND, 5 * SECOND, acked = 100)
        turns(5 * SECOND, 14 * SECOND, acked = 0)
        assertIs<PathNews.Silent>(silence.now())
        turns(14 * SECOND, 20 * SECOND, acked = 100, acks = Acks.OfAnyPath)
        assertIs<PathNews.Silent>(silence.now(), "the second path's answer spoke for the first")
        facts.roundTrip = 9 * SECOND
        turn(20 * SECOND, acked = 100, acks = Acks.OfAnyPath)
        assertIs<PathNews.Answering>(silence.now())
    }

    /** Fifty datagrams a second, each way: quiche is asked about once a second. */
    @Test
    fun quicheIsAskedOnceASecond() {
        for (at in SECOND until 11 * SECOND step 20 * MS) turn(at, acked = 100)
        assertTrue(facts.reads <= 12, "${facts.reads} reads in ten seconds")
    }

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000 * MS
    }
}
