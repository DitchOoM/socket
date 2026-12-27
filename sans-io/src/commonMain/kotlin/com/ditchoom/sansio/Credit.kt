package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import kotlin.concurrent.atomics.AtomicLong

/**
 * The bytes of kept slices their holders have released, counted for the machine that kept them: how a flow-controlled
 * protocol learns, without a lock, that its credit is back. The machine owns one per flow (an HTTP/2 or QUIC stream, a
 * WebSocket link) and passes it to [Inlet.keep]; the layer below calls [released] when such a slice is released, on
 * whatever thread released it; the machine [take]s the sum in its next [Machine.onFlush], which the wake guarantees.
 *
 * Lock-free and allocation-free: one atomic add per release, one exchange per take.
 */
@ExperimentalSansIoApi
public class Credit {
    private val sum = AtomicLong(0L)

    /** Told what the machine takes back: a replay recording's. Lane only. */
    internal var tap: CreditTap = CreditTap.None

    /**
     * Adds [bytes] released, then calls [wake] when the sum was empty, so the lane runs a flush that [take]s it. Any
     * thread. A sum already waiting needs no wake of its own: the release that made it non-empty woke the lane, and a
     * take after that wake takes this too.
     */
    public fun released(
        bytes: ByteCount,
        wake: LaneWake,
    ) {
        if (sum.fetchAndAdd(bytes.inWholeBytes) == 0L) wake.wake()
    }

    /** The bytes released since the last [take], which still takes them. For a choice that changes nothing a machine says: no recording has it. */
    @InternalSansIoApi
    public val waiting: ByteCount get() = sum.load().bytes

    /** The bytes released since the last take, and zero again. Lane only. */
    public fun take(): ByteCount {
        if (sum.load() == 0L) return ByteCount.ZERO
        val back = sum.exchange(0L)
        if (tap !== CreditTap.None) tap.taken(back)
        return back.bytes
    }
}

/**
 * A kept slice's memory (the buffer a [ByteSegments][com.ditchoom.buffer.pool.ByteSegments] run lends) that can pay its [Credit] before
 * it is released: the layer that reads the bytes calls [payCreditNow] when the holder keeps them past the read (`retain()`), so the
 * peer's window reopens while the memory stays pinned. The release that follows pays nothing more. A slice kept without a [Credit], or
 * one that cannot pay early, is not a `CreditedRun`.
 */
@ExperimentalSansIoApi
@SubclassOptInRequired(InternalSansIoApi::class)
public interface CreditedRun {
    /**
     * Adds this slice's length to its [Credit] and wakes the lane, as its release would, and makes that release pay nothing. Only the
     * slice's holder calls it, once, before it releases the slice; any thread. A second call does nothing.
     */
    public fun payCreditNow()
}
