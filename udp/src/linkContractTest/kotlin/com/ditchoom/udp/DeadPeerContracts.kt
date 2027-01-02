@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The timeout the machine of a dead-peer test gives its peer, on the virtual clock the test turns its host by. */
internal const val DEAD_PEER_TIMEOUT_NANOS = 30_000_000_000L

/**
 * A machine that sends one datagram to [peer] and ends [timeoutNanos] later, whatever else it hears: a refusal is recorded as a
 * hint and ends nothing. Its only clock is the `now` it is given.
 */
internal class GivesUpAfter(
    private val peer: PeerKey,
    private val timeoutNanos: Long,
) : DatagramMachine {
    private var sentAt = NEVER

    /** When the machine ended, on the clock it was given; [NEVER] until it has. */
    var endedAt = NEVER
        private set

    /** The refusals the network told it of: hints. */
    var hints = 0
        private set

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) = Unit

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        hints++
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = Unit

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (endedAt != NEVER) return DatagramWake.Idle
        if (sentAt == NEVER) {
            out.buffer(PeerKey.Unknown).writeByte(1)
            if (out.cut(peer) == com.ditchoom.sansio.Put.Taken) sentAt = now.raw
        }
        if (sentAt != NEVER && now.raw - sentAt >= timeoutNanos) {
            endedAt = now.raw
            return DatagramWake.Idle
        }
        return if (sentAt == NEVER) DatagramWake.at(now) else DatagramWake.at(Nanos(sentAt + timeoutNanos))
    }

    companion object {
        const val NEVER = -1L
    }
}

/** A link connected to a port nobody holds, over [engine]: what the early-refusal tests of an engine start from. */
private fun deadConnected(engine: DatagramEngine): LinkRig = deadConnectedTo(engine).first

/** [deadConnected] and the key of the dead peer it is connected to. */
private fun deadConnectedTo(engine: DatagramEngine): Pair<LinkRig, PeerKey> {
    val dead = LinkRig(openOn(engine, specOf(loopback4())))
    val deadKey = dead.local
    dead.close()
    return LinkRig(openOn(engine, specOf(loopback4(), Peering.OnePeer(deadKey)))) to deadKey
}

/**
 * What an engine's links do when a peer's host answers a datagram with "port unreachable", as the engine's own link states it
 * ([EarlyRefusal]): each engine states exactly one case, and the behaviour that case names is what the test asserts, so a link
 * that states one and does another fails here. The refusal is a hint only; the timeout that ends the link is [SocketLinkContract]'s.
 */
internal abstract class EarlyRefusalContract {
    protected abstract val engine: DatagramEngine

    @Test
    fun theLinkDoesWhatItsStatedEarlyRefusalSays() {
        val a = deadConnected(engine)
        try {
            when (a.link.info[LinkFacts.EarlyRefusal]) {
                // The socket reports the error: a send after it is refused as PortUnreachable.
                EarlyRefusal.OnALaterSend -> {
                    a.queue(PeerKey.Unknown, bytesOf(1))
                    assertSame(RecordOutcome.Sent, a.flush()[0])
                    // The error of the first datagram arrives as the socket becoming readable: that is the wait, not a sleep.
                    a.awaitReadable()
                    a.queue(PeerKey.Unknown, bytesOf(2))
                    val refused = assertIs<RecordOutcome.Refused>(a.flush()[0])
                    assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, refused.reason)
                }
                // The error is raised only to a read: every send is taken and the read that meets the answer has nothing.
                EarlyRefusal.OnARead -> {
                    a.queue(PeerKey.Unknown, bytesOf(1))
                    assertSame(RecordOutcome.Sent, a.flush()[0])
                    a.awaitReadable()
                    a.queue(PeerKey.Unknown, bytesOf(2))
                    assertSame(RecordOutcome.Sent, a.flush()[0])
                    val told = assertIs<ReceiveResult.PeerRefused>(a.link.receive(a.inbox))
                    assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, told.why)
                }
                // The platform keeps the error to itself while the link is open: every datagram is taken, none refused, a read has nothing.
                EarlyRefusal.NotGiven -> {
                    repeat(3) {
                        a.queue(PeerKey.Unknown, bytesOf(1 + it))
                        assertSame(RecordOutcome.Sent, a.flush()[0])
                    }
                    assertEquals(ReceiveResult.Empty, a.link.receive(a.inbox))
                }
            }
        } finally {
            a.close()
        }
    }

    /**
     * A closed loopback port answers with port unreachable. An engine whose socket raises that to a read tells the host which peer
     * it was about ([ReceiveResult.PeerRefused]) and the link stays open: the next read is empty and the next send is taken. An
     * engine that keeps the error to itself ([EarlyRefusal.NotGiven]) reads nothing.
     */
    @Test
    fun aReadThatMeetsTheAnswerNamesThePeerAndLeavesTheLinkOpen() {
        val (a, deadKey) = deadConnectedTo(engine)
        try {
            a.queue(PeerKey.Unknown, bytesOf(1))
            assertSame(RecordOutcome.Sent, a.flush()[0])
            if (a.link.info[LinkFacts.EarlyRefusal] == EarlyRefusal.NotGiven) {
                assertEquals(ReceiveResult.Empty, a.link.receive(a.inbox))
                return
            }
            a.awaitReadable()
            val told = assertIs<ReceiveResult.PeerRefused>(a.link.receive(a.inbox))
            assertEquals(deadKey, told.peer)
            assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, told.why)
            assertEquals(ReceiveResult.Empty, a.link.receive(a.inbox), "the error was consumed, nothing else waits")
            a.queue(PeerKey.Unknown, bytesOf(2))
            assertSame(RecordOutcome.Sent, a.flush()[0], "the link is as open as before")
        } finally {
            a.close()
        }
    }
}

/** A machine that writes one byte to each of [targets] once, and records whom it was told the network refused and how many links it lost. */
internal class SendsOnceTo(
    private val targets: List<PeerKey>,
) : DatagramMachine {
    private var written = 0

    val refused = ArrayList<PeerKey>()

    var linksLost = 0
        private set

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) = Unit

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        refused += peer
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        linksLost++
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        while (written < targets.size) {
            out.buffer(PeerKey.Unknown).writeByte(1)
            if (out.cut(targets[written]) == com.ditchoom.sansio.Put.Full) return DatagramWake.at(now)
            written++
        }
        return DatagramWake.Idle
    }
}
