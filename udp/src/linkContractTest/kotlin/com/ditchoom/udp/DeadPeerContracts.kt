@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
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
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: EcnMark,
        now: Nanos,
    ) = Unit

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        hints++
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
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
private fun deadConnected(engine: DatagramEngine): LinkRig {
    val dead = LinkRig(openOn(engine, specOf(loopback4())))
    val deadKey = dead.local
    dead.close()
    return LinkRig(openOn(engine, specOf(loopback4(), Peering.Connected(deadKey))))
}

/**
 * An engine whose links state [EarlyRefusal.OnALaterSend]: its socket reports the answer of a peer's host, and a send after it is
 * refused. The refusal is a hint only; the timeout that ends the link is [SocketLinkContract]'s.
 */
internal abstract class EarlyRefusalGivenContract {
    protected abstract val engine: DatagramEngine

    @Test
    fun aSendAfterTheDeadPortAnsweredIsRefusedAsPortUnreachable() {
        val a = deadConnected(engine)
        try {
            assertSame(EarlyRefusal.OnALaterSend, assertIs<StatesEarlyRefusal>(a.link).earlyRefusal)
            a.queue(PeerKey.Unknown, bytesOf(1))
            assertSame(RecordOutcome.Sent, a.flush()[0])
            // The error of the first datagram arrives as the socket becoming readable: that is the wait, not a sleep.
            a.awaitReadable()
            a.queue(PeerKey.Unknown, bytesOf(2))
            val refused = assertIs<RecordOutcome.Refused>(a.flush()[0])
            assertSame(DatagramRefusal.PortUnreachable, refused.reason)
        } finally {
            a.close()
        }
    }
}

/**
 * An engine whose links state [EarlyRefusal.OnARead]: the socket reports the answer of a peer's host only to a read, so every send is
 * taken and the read that meets the answer has nothing.
 */
internal abstract class EarlyRefusalOnAReadContract {
    protected abstract val engine: DatagramEngine

    @Test
    fun everySendIsTakenAndTheReadThatMeetsTheAnswerHasNothing() {
        val a = deadConnected(engine)
        try {
            assertSame(EarlyRefusal.OnARead, assertIs<StatesEarlyRefusal>(a.link).earlyRefusal)
            a.queue(PeerKey.Unknown, bytesOf(1))
            assertSame(RecordOutcome.Sent, a.flush()[0])
            // The answer arrives as the socket becoming readable: that is the wait, not a sleep.
            a.awaitReadable()
            a.queue(PeerKey.Unknown, bytesOf(2))
            assertSame(RecordOutcome.Sent, a.flush()[0])
            assertEquals(ReceiveResult.Empty, a.link.receive(a.inbox))
        } finally {
            a.close()
        }
    }
}

/**
 * An engine whose links state [EarlyRefusal.NotGiven]: the platform keeps the error to itself while the link is open, so every
 * datagram is taken, none is refused, and a read has nothing.
 */
internal abstract class EarlyRefusalNotGivenContract {
    protected abstract val engine: DatagramEngine

    @Test
    fun everyDatagramToTheDeadPortIsTakenAndNoneRefused() {
        val a = deadConnected(engine)
        try {
            assertSame(EarlyRefusal.NotGiven, assertIs<StatesEarlyRefusal>(a.link).earlyRefusal)
            repeat(3) {
                a.queue(PeerKey.Unknown, bytesOf(1 + it))
                assertSame(RecordOutcome.Sent, a.flush()[0])
            }
            assertEquals(ReceiveResult.Empty, a.link.receive(a.inbox))
        } finally {
            a.close()
        }
    }
}
