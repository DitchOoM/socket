@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp.sansio

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.tcp.ByteStreamLink
import com.ditchoom.tcp.LinkCounts
import com.ditchoom.tcp.MockTcpClientConnection
import com.ditchoom.tcp.OrderedWrites
import com.ditchoom.tcp.TcpEngine
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The peer resets while a gathered write of a machine is on its way: the machine's link hears of it, and none of the write counts as sent.
 * A link that took the write's answer for granted would report bytes the peer never had.
 */
class ResetUnderAMachinesWriteTests {
    @Test
    fun theLinkTellsTheResetAndCountsNoneOfTheWriteAsSent() =
        runTest {
            val told = Told()
            val counts = Counts()
            ByteStreamLink(
                ResetUnderAWrite().asTestConnection(),
                counts,
            ).writeAll(listOf("head ".toReadBuffer(), "body ".toReadBuffer(), "tail".toReadBuffer()), told)
            assertEquals(0, told.written, "writes told as written")
            assertIs<End.PeerReset>(told.ends.single())
            assertEquals(0L, counts.sent, "bytes counted as sent")
        }

    @Test
    fun theMachineOnTopEndsWithTheReset() =
        runTest {
            val ending = Ending()
            val last =
                withContext(Dispatchers.Default) {
                    // The peer says nothing, so only the write can end the link: a link that hides its failure waits here for ever.
                    withTimeout(10.seconds) {
                        Session(Speaks(ending), Limits.Default, Reconnect.Never)
                            .runOn(ResetUnderAWrite().asTestConnection().transport(TransportConfig.Default))
                            .last
                    }
                }
            assertIs<End.PeerReset>(last)
            assertIs<End.PeerReset>(ending.of)
        }

    /** A connection whose peer resets under every write, and sends nothing. */
    private class ResetUnderAWrite(
        private val inner: MockTcpClientConnection = MockTcpClientConnection(),
    ) : TcpEngine by inner {
        override val isOpen: Boolean get() = true

        override val scopedReads: TcpReads =
            TcpReads(
                object : ChunkReads {
                    override suspend fun next(deadline: Duration): Any = awaitCancellation()
                },
            )

        override val scopedSends: ChunkedSends =
            ScopedSends(OrderedWrites(VirtualClock(), { _, _ -> reset() }, { _, _ -> reset() }), scopedReads)

        private fun reset(): Nothing = throw TransportException(TransportFailure.Closed.ConnectionReset())
    }

    private class Told : LinkWrites {
        var written = 0
            private set
        val ends = mutableListOf<End>()

        override fun written() {
            written++
        }

        override fun ended(end: End) {
            ends += end
        }
    }

    private class Counts : LinkCounts {
        var sent = 0L
            private set

        override fun received(bytes: Long) = Unit

        override fun sent(bytes: Long) {
            sent += bytes
        }
    }

    private class Ending {
        var of: Failure? = null
    }

    /** Sends one message as soon as it can, and keeps how it ended. */
    private class Speaks(
        private val ending: Ending,
    ) : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                private var owed = true

                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want = Want.More

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next {
                    if (owed) {
                        out.buffer().writeInt(42)
                        owed = false
                    }
                    return Next.Idle
                }

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) {
                    ending.of = end
                }
            }

        override fun verdict(end: Failure): Failure = end
    }
}
