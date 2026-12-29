@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.HeldOver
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

    @Test
    fun aBreakAfterTheSendersEndIsTold() {
        val told = ArrayList<ReadState>()
        val reader = SeatReader(Nothing, Fresh, { })
        assertEquals(PushInstall.Installed, reader.push(quietReceiver(), HeldOver.Nothing) { told += it })
        assertEquals(true, reader.startPush())
        reader.ended(StreamEnd.Known.PeerFinished)
        val broke = TransportException(ClosedFault.Closed)
        reader.fail(broke)
        reader.fail(TransportException(ClosedFault.Closed))
        assertEquals(listOf("Finished", "Failed"), told.map { if (it is ReadState.Failed) "Failed" else "Finished" })
        assertEquals(broke, (told.last() as ReadState.Failed).cause)
    }
}
