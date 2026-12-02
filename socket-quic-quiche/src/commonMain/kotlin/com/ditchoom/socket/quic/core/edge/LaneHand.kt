@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a caller's bounded wait for a block on the setup lane answered. */
internal sealed interface LaneAnswer<out T> {
    /** The block returned [value], which is the caller's now. */
    class Done<T>(
        val value: T,
    ) : LaneAnswer<T>

    /** The bound passed first: what the block makes is released on the lane, by the block or by its hand. */
    data object Late : LaneAnswer<Nothing>
}

/**
 * The one atomic word a lane block's result is handed to its waiting caller by, decided once: a result that lands before
 * the caller leaves is the caller's, and one that lands after is [release]d where it lands. A block that fails lands
 * nothing; it released what it made itself.
 */
@Published
internal class LaneHand<T>(
    private val release: (T) -> Unit,
) {
    private val state = AtomicReference<HandState<T>>(HandState.Waiting)

    /** On the lane: runs [block] and hands what it returns to the caller, or tells the caller it failed. */
    suspend fun handOver(block: suspend () -> T): T {
        var ended = BlockEnd.Threw
        try {
            return block().also {
                ended = BlockEnd.Returned
                land(it)
            }
        } finally {
            when (ended) {
                BlockEnd.Returned -> Unit
                BlockEnd.Threw -> state.compareAndSet(HandState.Waiting, HandState.Failed)
            }
        }
    }

    /** Hands [value] to the caller, or releases it when the caller already left. */
    private fun land(value: T) {
        if (!state.compareAndSet(HandState.Waiting, HandState.Landed(value))) release(value)
    }

    /**
     * On the caller, once it stops waiting: the result if one landed, [HandState.Failed] if the block threw, else
     * [HandState.Left], and the lane keeps what the block makes.
     */
    fun close(): HandState.Closed<T> {
        while (true) {
            when (val now = state.load()) {
                is HandState.Closed -> return now
                is HandState.Waiting -> if (state.compareAndSet(now, HandState.Left)) return HandState.Left
            }
        }
    }
}

/** Where a lane block's hand-over stands. */
internal sealed interface HandState<out T> {
    data object Waiting : HandState<Nothing>

    /** Decided: nothing changes it again. */
    sealed interface Closed<out T> : HandState<T>

    /** The block's result, the caller's. */
    class Landed<T>(
        val value: T,
    ) : Closed<T>

    /** The block threw before the caller left: its failure is the caller's, and it released what it made. */
    data object Failed : Closed<Nothing>

    /** The caller left before a result landed: one that lands later is released where it lands. */
    data object Left : Closed<Nothing>
}

/** How a lane block ended. */
private enum class BlockEnd { Returned, Threw }
