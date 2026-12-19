package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.SlabSourceStopped
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What asking a [SlabSource] for its slab came to. */
internal sealed interface SlabMade {
    class Made(
        val slab: ReceiveSlab,
    ) : SlabMade

    /** The factory threw or made memory without an address, or the source was freed with its loop. */
    class Failed(
        val failure: Throwable,
    ) : SlabMade
}

/**
 * The one receive slab the link-lane sockets of a loop share, made from the loop's buffer factory by the first of them and freed
 * with the loop. A loop reads one socket at a time and hands the read on before it makes the next, so the sockets need no slab each;
 * a connection holds none, so an idle one costs no receive memory. [slots] and [slotBytes] are the loop's batch: what its datagram
 * class says a datagram can be.
 */
@Published
@OptIn(ExperimentalAtomicApi::class)
internal class SlabSource(
    private val limits: BatchLimits,
    private val factory: BufferFactory,
) {
    private val state = AtomicReference<Held>(Held.Nothing)

    private sealed interface Held {
        data object Nothing : Held

        class Slab(
            val slab: ReceiveSlab,
        ) : Held

        data object Freed : Held
    }

    /** The slab, made by the first call. Any thread. */
    fun slab(): SlabMade {
        while (true) {
            when (val seen = state.load()) {
                is Held.Slab -> return SlabMade.Made(seen.slab)
                is Held.Freed -> return SlabMade.Failed(SlabSourceStopped())
                is Held.Nothing -> {
                    val made =
                        when (val bytes = factory.nativeBytes(limits.maxDatagrams * limits.maxDatagramSize)) {
                            is MadeMemory.Made -> ReceiveSlab(bytes.bytes, limits.maxDatagrams, limits.maxDatagramSize)
                            is MadeMemory.Failed -> return SlabMade.Failed(bytes.failure)
                        }
                    if (state.compareAndSet(seen, Held.Slab(made))) return SlabMade.Made(made)
                    made.free()
                }
            }
        }
    }

    /** The loop stopped: frees the slab, if one was made. Once. */
    fun free() {
        when (val seen = state.exchange(Held.Freed)) {
            is Held.Slab -> seen.slab.free()
            is Held.Nothing, is Held.Freed -> Unit
        }
    }
}
