@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A lent connect whose factory cannot give its io addressable slots fails in its setup, off the loop: the loop and
 * every other connection on it go on, and the channel is free again.
 */
class CoreLentSetupFailureTests {
    /** The network's memory, except a datagram slot's, which has no address. */
    private class NoSlotMemory(
        private val real: BufferFactory = BufferPool.io,
    ) : BufferFactory by real {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer =
            if (size ==
                MAX_DATAGRAM.bytes
            ) {
                BufferFactory.managed().allocate(size, byteOrder)
            } else {
                real.allocate(size, byteOrder)
            }
    }

    @Test
    fun aLentConnectWhoseSlotsCannotBeMadeFailsAloneAndLeavesItsChannelFree() =
        recordedBlocking {
            val (listener, handlers) = echoingOwnedListener()
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                // Both on one loop: the owned connection started it, so only the lent io's slots need the failing memory.
                val owned = connectCore(realClock, listener.port.number, loops = loops)
                assertSharedPortEchoes(owned.connection.public(), 0)
                val at = SocketAddress(IpAddress(LENT_LOOPBACK), Port(listener.port.number))
                // The entry a connectQuic over a channel runs, with memory whose datagram slots have no address.
                val failed =
                    runCatching {
                        connectOverLent(
                            shared.quic,
                            at,
                            Host("localhost"),
                            coreTestOptions,
                            ConnectDeadline.after(LENT_WAIT, realClock.clocks),
                            NoSlotMemory(),
                            loops,
                        )
                    }
                assertTrue(failed.isFailure, "the connect without addressable slots failed")
                assertTrue(claimable(shared.quic), "the channel is free again")
                assertSharedPortEchoes(owned.connection.public(), 1)
                owned.connection.closeNow(QuicError.NoError)
            } finally {
                loops.close()
                handlers.cancel()
                listener.closeAll()
                shared.close()
            }
        }
}
