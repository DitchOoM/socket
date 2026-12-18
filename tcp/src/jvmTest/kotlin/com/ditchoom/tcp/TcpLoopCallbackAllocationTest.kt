@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.receiveFrames
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A frame callback's echo on the loop costs the loop's thread nothing: reading the chunk, finding and decoding the frame, the
 * callback, queuing the reply and sending it allocate no bytes once warm. Gate: the smallest window of round trips is 0 B on the
 * loop's thread, whose id the first callback records.
 */
class TcpLoopCallbackAllocationTest {
    @Test
    fun anEchoCallbackOnTheLoopAllocatesNothingOnTheLoopThread() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
                val loopThread = AtomicLong(-1L)
                wire.served.receiveFrames(codec) { t: Tick, reply ->
                    loopThread.set(Thread.currentThread().threadId())
                    reply.trySend(t, codec)
                }
                val out =
                    Tick().also {
                        it.id = 1
                        it.payload = 24
                    }

                suspend fun roundTrip() {
                    wire.client.write(out, codec).orReturn { error("send $it") }
                    wire.client.read(codec) { _: Tick -> }.orReturn { error("read $it") }
                }
                repeat(WARM_UP) { roundTrip() }
                val id = loopThread.get()
                var smallest = Long.MAX_VALUE
                repeat(AllocationWindows.WINDOWS) {
                    // The loop's thread allocates while the client's round trips drive it; the client's own bytes are not this thread's.
                    smallest = minOf(smallest, AllocationWindows.bytesOn(id) { repeat(ROUNDS) { roundTrip() } })
                }
                assertEquals(0L, smallest, "bytes the loop thread allocated over $ROUNDS echoes (smallest window)")
            } finally {
                wire.close()
            }
        }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 2_000
    }
}
