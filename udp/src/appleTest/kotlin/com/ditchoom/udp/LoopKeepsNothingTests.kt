@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class, ExperimentalNativeApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.withinTurn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.testshared.Growth
import com.ditchoom.testshared.goesInTime
import com.ditchoom.testshared.growthOf
import com.ditchoom.testshared.isGone
import com.ditchoom.testshared.putAsideBy
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a datagram loop's thread does leaves nothing alive once the loop's pass is over: the thread runs for as long as the loop does, so what
 * waits for its end waits for ever. See [growthOf].
 */
internal class LoopKeepsNothingTests {
    private val engine = DarwinDatagramEngine(BufferFactory.deterministic())
    private val loops =
        SharedLinkLoops(engine, TransportConfig.Default.clocks.monotonic, linkTestFactory, LoopsOptions.Default.withThreads(1))

    /** Sends one datagram and the next when it was answered, as often as it is asked to. */
    private class Rally(
        private val to: PeerKey,
    ) : DatagramMachine by NumberedEcho(0) {
        private var owed = 0
        private var left = 0
        private var over = CompletableDeferred<Unit>()

        fun begin(
            rounds: Int,
            told: CompletableDeferred<Unit>,
        ) {
            left = rounds
            owed = 1
            over = told
        }

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            if (--left == 0) over.complete(Unit) else owed = 1
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (owed == 0) return DatagramWake.Idle
            out.buffer(PeerKey.Unknown).writeByte(1)
            if (out.cut(to) == Put.Taken) owed = 0
            return DatagramWake.Idle
        }
    }

    private suspend fun DatagramLoop.take(opened: Opened.Link) {
        val added = CompletableDeferred<LinkAdded>()
        post { host, _ -> added.complete(host.add(opened.local, opened.link)) }
        assertSame(LinkAdded.Added, added.await())
    }

    private fun rallied(peering: (PeerKey) -> Peering): Growth =
        runBlocking {
            try {
                val far = openOn(engine, specOf(loopback4()))
                loops.host(NumberedEcho(1)).take(far)
                val rally = Rally(far.local)
                val near = loops.host(rally)
                near.take(openOn(engine, specOf(loopback4(), peering(far.local))))
                growthOf(ROUNDS) { rounds ->
                    val over = CompletableDeferred<Unit>()
                    near.post { _, _ -> rally.begin(rounds, over) }
                    over.await()
                }
            } finally {
                loops.close()
            }
        }

    @Test
    fun aDatagramSentAndOneReceivedOnAConnectionKeepNothing() {
        val growth = rallied { Peering.OnePeer(it) }
        println("[loop] connection: $growth")
        assertTrue(growth.nothingKept, "a round on a connection: $growth")
    }

    /** A control: a POSIX socket makes nothing for Objective-C, so this holds without the turn's pool too (`PassLetsGoTests` is the pool's test). */
    @Test
    fun aDatagramSentAndOneReceivedOnASocketKeepNothing() {
        val growth = rallied { Peering.AnyPeer }
        println("[loop] socket: $growth")
        assertTrue(growth.nothingKept, "a round on a socket: $growth")
    }

    /** A control, as the one above. */
    @Test
    fun aCallerResumedByTheLoopKeepsNothing() =
        runBlocking {
            try {
                val loop = loops.host(NumberedEcho(1))
                val growth =
                    growthOf(ROUNDS) { rounds ->
                        repeat(rounds) {
                            val said = CompletableDeferred<Unit>()
                            // Waits already when the loop answers, so it is the loop's thread that hands it to its dispatcher.
                            val heard = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { said.await() }
                            loop.post { _, _ -> said.complete(Unit) }
                            heard.join()
                        }
                    }
                println("[loop] resumed caller: $growth")
                assertTrue(growth.nothingKept, "a caller resumed: $growth")
            } finally {
                loops.close()
            }
        }

    /**
     * What a send leaves for the end of the thread's turn, counted before that end: nothing, so a turn of many datagrams holds no more than
     * one of one. The pass has several, since a block for the pass and one for each datagram are different mistakes.
     */
    @Test
    fun aSendPutsNothingAsideForTheEndOfTheTurn() {
        val far = LinkRig(openOn(engine, specOf(loopback4())))
        val near = LinkRig(openOn(engine, specOf(loopback4(), Peering.OnePeer(far.local))))
        try {
            val aside =
                putAsideBy(ROUNDS) { rounds ->
                    repeat(rounds) {
                        repeat(DATAGRAMS) { near.queue(far.local, DATAGRAM) }
                        // As many as the link has places for, and the rest as completions free them: a simulator may answer its earlier sends later.
                        near.flushAll()
                        // Arrived, so that there is room for the next pass.
                        far.receive(DATAGRAMS)
                    }
                }
            println("[send] pass of $DATAGRAMS: $aside")
            assertTrue(aside.nothingKept, "a pass of $DATAGRAMS datagrams: $aside")
        } finally {
            near.close()
            far.close()
        }
    }

    /** The blocks a link sends by hold the link, and it holds them: closing it ends that. */
    @Test
    fun aClosedLinkThatSentIsLetGoOf() {
        val link = withinTurn { sentAndClosed() }
        assertTrue(goesInTime { link.isGone() }, "the link is kept after its close")
    }

    /** In a function of its own, so that no variable of the test keeps the link. */
    private fun sentAndClosed(): WeakReference<DatagramLink> {
        val far = LinkRig(openOn(engine, specOf(loopback4())))
        val near = LinkRig(openOn(engine, specOf(loopback4(), Peering.OnePeer(far.local))))
        near.queue(far.local, DATAGRAM)
        near.flush()
        near.close()
        far.close()
        return WeakReference(near.link)
    }

    private companion object {
        val DATAGRAM = ByteArray(100)
        const val DATAGRAMS = 8
        const val ROUNDS = 4_000
    }
}
