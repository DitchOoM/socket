@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which ends a receiver is told: the sender's end, and then that the connection broke or was closed, once. */
class SeatReaderReceiverEndsTest {
    private object Nothing : ChannelRead {
        override fun read(into: PlatformBuffer): Int = 0
    }

    private object Fresh : ChunkSource {
        override fun take(): PlatformBuffer = BufferFactory.Default.allocate(8.bytes)

        override fun giveBack(buffer: PlatformBuffer) = Unit
    }

    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun receiver(): FrameFeed<Tick> {
        val codec = TickCodec()
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = 64.bytes,
            handler = { _, _ -> },
            link = FakeTcpConnection(),
            memory = BufferFactory.Default,
            clock = Still,
            replyCap = 64.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
        )
    }

    @Test
    fun aBreakAfterTheSendersEndIsTold() {
        val told = ArrayList<ReadState>()
        val reader = SeatReader(Nothing, Fresh, { })
        assertEquals(PushInstall.Installed, reader.push(receiver()) { told += it })
        reader.ended(StreamEnd.Known.PeerFinished)
        val broke = TransportException(ClosedFault.Closed)
        reader.fail(broke)
        reader.fail(TransportException(ClosedFault.Closed))
        assertEquals(listOf("Finished", "Failed"), told.map { if (it is ReadState.Failed) "Failed" else "Finished" })
        assertEquals(broke, (told.last() as ReadState.Failed).cause)
    }
}
