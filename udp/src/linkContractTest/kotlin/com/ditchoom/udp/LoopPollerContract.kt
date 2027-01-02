@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What becomes of a loop's machines when its poller refuses: to watch one link, or to open at all. */
internal abstract class LoopPollerContract {
    protected abstract val engine: DatagramEngine

    /** A poller that cannot change what it watches a socket for. */
    private class CannotWatchForRoom(
        private val real: LoopWaiting,
    ) : LoopWaiting by real {
        override val poller: Poller =
            object : Poller by real.poller {
                override fun interest(
                    token: Int,
                    write: WriteInterest,
                ): PollerAnswer = PollerAnswer.Refused(PollerRefused(ENOMEM))
            }
    }

    /** A link whose socket has no room, and will say when it has. */
    private class Full(
        link: DatagramLink,
    ) : DatagramLink by link {
        override val sendWait: SendWait get() = SendWait.SocketFull
        override val roomWake: RoomWake get() = RoomWake.Signalled
    }

    private class ToldItsLoss(
        private val told: CompletableDeferred<DatagramRefusal.LinkRefusal>,
    ) : DatagramMachine by NumberedEcho(0) {
        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) {
            told.complete(why)
        }
    }

    private suspend fun DatagramLoop.add(
        opened: Opened.Link,
        link: DatagramLink,
    ) {
        val added = CompletableDeferred<LinkAdded>()
        post { host, _ -> added.complete(host.add(opened.local, link)) }
        assertSame(LinkAdded.Added, added.await())
    }

    /** A machine that echoes, and the address it does that at. */
    private suspend fun DatagramLoops.echo(): PeerKey {
        val opened = openOn(engine, specOf(loopback4()))
        host(NumberedEcho(5)).add(opened, opened.link)
        return opened.local
    }

    private fun LinkRig.hearsFrom(echo: PeerKey) {
        queue(echo, bytesOf(9))
        flush()
        assertEquals(echo to listOf<Byte>(9, 5), receive(1).single())
    }

    private fun looped(
        makeWaiting: () -> LoopWaiting,
        body: suspend DatagramLoops.(LinkRig) -> Unit,
    ): TestResult =
        runTest {
            val loops = SharedLinkLoops(engine, TransportConfig.Default.clocks.monotonic, linkTestFactory, makeWaiting = makeWaiting)
            val client = LinkRig(openOn(engine, specOf(loopback4())))
            try {
                loops.body(client)
            } finally {
                loops.close()
                client.close()
            }
        }

    @Test
    fun aLinkThePollerCannotWatchForRoomIsLostAndTheOtherMachinesOfTheLoopGoOn(): TestResult =
        looped({ CannotWatchForRoom(waitingFor(engine)) }) { client ->
            val other = echo()
            client.hearsFrom(other)
            val told = CompletableDeferred<DatagramRefusal.LinkRefusal>()
            val opened = openOn(engine, specOf(loopback4()))
            host(ToldItsLoss(told)).add(opened, Full(opened.link))
            // Why the poller refused, and not only that the link is closed.
            val why = assertIs<End.Threw>(assertIs<DatagramRefusal.LinkRefusal.NotWatched>(told.await()).why)
            assertEquals(ENOMEM, assertIs<PollerRefused>(why.cause).code)
            // Its socket is closed: the port can be bound again.
            LinkRig(openOn(engine, specOf(opened.local))).close()
            client.hearsFrom(other)
        }

    /** A process at its descriptor limit cannot open a poller. The machine is told, and what it starts from there has a loop again. */
    @Test
    fun aLoopThatCannotOpenItsPollerTellsItsMachineAndTheNextOneGetsANewLoop(): TestResult {
        var opens = 0
        return looped({ if (opens++ == 0) throw PollerRefused(EMFILE) else waitingFor(engine) }) { client ->
            val first = CompletableDeferred<LoopEnd>()
            val again = CompletableDeferred<LoopEnd>()
            host(NumberedEcho(1)) { how ->
                host(NumberedEcho(2)) { again.complete(it) }.close()
                first.complete(how)
            }
            assertIs<PollerRefused>(assertIs<LoopEnd.LoopFailed>(first.await()).cause.cause)
            assertSame(LoopEnd.Closed, again.await())
            client.hearsFrom(echo())
        }
    }

    private companion object {
        const val ENOMEM = 12
        const val EMFILE = 24
    }
}
