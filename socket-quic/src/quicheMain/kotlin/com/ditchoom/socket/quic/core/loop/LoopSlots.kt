package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.ReadyTokens
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.pool.IntStack

/** A loop's poller tokens and the slot each names; a token given back is the next one taken. Loop thread. */
@LoopOnly
internal class LoopSlots {
    private val slots = ArrayList<LoopSlot>()
    private val free = IntStack()

    val size: Int get() = slots.size

    operator fun get(token: Int): LoopSlot = slots[token]

    operator fun set(
        token: Int,
        slot: LoopSlot,
    ) {
        slots[token] = slot
    }

    /** A token naming [slot]. */
    fun take(slot: LoopSlot): Int {
        val token = free.popOr { slots.size.also { slots.add(LoopSlot.Empty) } }
        slots[token] = slot
        return token
    }

    /** [token] names nothing, and is the next taken. */
    fun giveBack(token: Int) {
        slots[token] = LoopSlot.Empty
        free.push(token)
    }

    /** Each socket [ready] names may hold datagrams; [ready] names none after. */
    fun readable(ready: ReadyTokens) {
        for (i in 0 until ready.count) {
            when (val slot = slots[ready.tokenAt(i)]) {
                is LoopSlot.Taken -> slot.endpoint.readable(Via.Carrying)
                is LoopSlot.Second -> slot.endpoint.readable(Via.Probing)
                is LoopSlot.Member -> slot.seat.readable()
                is LoopSlot.Empty -> Unit
            }
        }
        ready.clear()
    }

    /** Empties every slot, each before [each] is handed what it held, then drops them all. */
    fun clear(each: (LoopSlot) -> Unit) {
        for (i in 0 until slots.size) {
            val slot = slots[i]
            slots[i] = LoopSlot.Empty
            each(slot)
        }
        slots.clear()
    }
}
