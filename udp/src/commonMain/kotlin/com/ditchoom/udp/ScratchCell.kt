package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The one receive buffer of an endpoint, allocated by its first receive and reused by every later one, so a receive allocates
 * nothing per datagram. Its life is the endpoint's: [retire] (any thread, from close) frees it at once when no receive holds it,
 * and otherwise the holding receive frees it at [release]; a receive that starts after [retire] is refused ([Acquired.Retired]).
 * It is the only owner, so a close racing a receive can never free memory the kernel is writing into.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalDatagramLoopApi
class ScratchCell(
    private val factory: BufferFactory,
    private val size: ByteCount,
) {
    private enum class Phase { Unallocated, Idle, Held, Retired }

    /** What [acquire] answered. */
    enum class Acquired {
        /** [buffer] is the caller's until [release]. */
        Held,

        /** The endpoint ended: there is no buffer to receive into. */
        Retired,

        /** Another receive holds the buffer: a second concurrent receive on one endpoint, which the contract forbids. */
        Overlapped,
    }

    private val phase = AtomicReference(Phase.Unallocated)

    /** The buffer: meaningful only between an [acquire] that answered [Acquired.Held] and the [release]. */
    lateinit var buffer: PlatformBuffer
        private set

    /** Takes the buffer, cleared for a receive. One receive at a time: a second answers [Acquired.Overlapped]. */
    fun acquire(): Acquired {
        while (true) {
            when (phase.load()) {
                Phase.Retired -> return Acquired.Retired
                Phase.Held -> return Acquired.Overlapped
                Phase.Unallocated -> {
                    if (phase.compareAndSet(Phase.Unallocated, Phase.Held)) {
                        // Held before the buffer exists, so a retire racing the allocation sees a holder and leaves the free to it.
                        buffer = factory.allocate(size)
                        return Acquired.Held
                    }
                }
                Phase.Idle ->
                    if (phase.compareAndSet(Phase.Idle, Phase.Held)) {
                        buffer.resetForWrite()
                        return Acquired.Held
                    }
            }
        }
    }

    /** The receive is over: the buffer is idle again, or freed if the endpoint ended meanwhile. */
    fun release() {
        if (!phase.compareAndSet(Phase.Held, Phase.Idle)) buffer.freeNativeMemory()
    }

    /** The endpoint ended: frees the buffer now when idle, else at the holding receive's [release]. Idempotent. */
    fun retire() {
        while (true) {
            when (val now = phase.load()) {
                Phase.Retired -> return
                Phase.Unallocated, Phase.Held -> if (phase.compareAndSet(now, Phase.Retired)) return
                Phase.Idle ->
                    if (phase.compareAndSet(now, Phase.Retired)) {
                        buffer.freeNativeMemory()
                        return
                    }
            }
        }
    }
}
