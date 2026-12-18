package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.conn.SessionScratch
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.PoolSlot
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.link.SlabSource

/**
 * Lanes for threads that send in place, shared by a client loop's connections. A thread that finds none free hands its
 * send to the loop, so the count bounds memory, not correctness. A lane is one of the pool's size classes, filled with
 * datagrams.
 */
internal const val LOOP_LANES = 8

/**
 * A spare batch for a loop's [LoopSend], from the factory its first connection brought. On the JDK stack a spare the
 * channel cannot write from is refused here, so every batch a JDK socket is handed has a view.
 */
internal fun spareOf(
    factory: BufferFactory,
    stack: NetStack,
    datagrams: DatagramClass,
): SpareMade {
    val buffer = factory.allocate(datagrams.sendBytes.bytes)
    val bytes =
        when (val made = NativeBytes.of(buffer)) {
            is Addressed.Native -> made.bytes
            is Addressed.NotAddressable -> {
                buffer.freeNativeMemory()
                return SpareMade.Refused
            }
        }
    when (stack) {
        is NetStack.Native -> Unit
        is NetStack.Jdk ->
            when (jdkViewsOf(stack, listOf(ReceiveBuffer(0, bytes)))) {
                is JdkViewsMade.Made -> Unit
                is JdkViewsMade.NotJdkMemory -> {
                    bytes.free()
                    return SpareMade.Refused
                }
            }
    }
    return SpareMade.Made(SendBatch(bytes, datagrams.sendLimits))
}

/**
 * A loop on its thread, with what its sockets receive through and the memory its connections share: the batch the loop
 * collects their output into and the lanes threads that are not the loop send from.
 */
internal class RunningLoop(
    val loop: Loop,
    val io: LoopIo,
    val shared: LoopMemory,
    /** Held by the loop until it stops and by each connection until its memory is freed; frees [shared], [out] and [lanes]. */
    val hold: MemoryHold<LoopEnd>,
    /** How finely the loop's timed waits wake: what its connections pace within. */
    val waits: WaitResolution,
    val out: LoopSend,
    val lanes: CallerLanes,
    /** What its client connections copy a session ticket or token through. */
    val sessions: FixedPool<SessionScratch>,
    /** The threads that run its connections' handlers: its set's, made by the first connection that runs any. */
    val handlers: PoolSlot,
    /** The receive slab the link-lane sockets of this loop share; made by the first, freed with the loop. */
    val slabs: SlabSource,
)
