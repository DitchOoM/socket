@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a plain-form stream still has a direction its block could leave open. */
internal enum class PlainState { Open, Done }

/** A stream opened in the plain form: whether its block could still leave a direction open, and how that is cut. */
internal interface PlainStream {
    fun plainState(): PlainState

    fun cut()
}

/** The plain-form streams of one connection, newest first, or that its block ended. */
private sealed interface PlainList {
    data object Empty : PlainList

    /** [stream], then the streams opened before it; [next] is moved past done ones as later opens walk by. */
    class Listed(
        val stream: PlainStream,
        next: PlainList,
    ) : PlainList {
        @Volatile var next: PlainList = next
    }

    data object BlockEnded : PlainList
}

/**
 * A connection's plain-form streams, so its block's end cuts those still open. Lock-free: an open pushes one node with
 * one compare-and-set on the head, and on its way unlinks every stream that is done, wherever it sits, so the list
 * holds the open streams, not every stream the connection opened. A stream once done stays done, a node is only ever
 * linked at the head, and an unlink only points a node past done ones: two opens unlinking at once can at worst leave a
 * done stream linked for the next open to drop, never lose an open one.
 */
@Published
internal class PlainStreams {
    private val head = AtomicReference<PlainList>(PlainList.Empty)

    /** [stream] was opened in the plain form; one opened after the block ended is cut at once. */
    fun opened(stream: PlainStream) {
        while (true) {
            val seen = head.load()
            val rest =
                when (seen) {
                    is PlainList.BlockEnded -> return stream.cut()
                    is PlainList.Empty, is PlainList.Listed -> pruned(seen)
                }
            if (head.compareAndSet(seen, PlainList.Listed(stream, rest))) return
        }
    }

    /** The block ended: every plain-form stream still open is cut, once. */
    fun blockEnded() {
        var at = head.exchange(PlainList.BlockEnded)
        while (true) {
            at =
                when (at) {
                    is PlainList.Listed -> {
                        if (at.stream.plainState() == PlainState.Open) at.stream.cut()
                        at.next
                    }
                    is PlainList.Empty, is PlainList.BlockEnded -> return
                }
        }
    }

    /** How many streams are listed: the open ones, and done ones no open has walked past yet. */
    fun listed(): Int {
        var count = 0
        var at = head.load()
        while (true) {
            at =
                when (at) {
                    is PlainList.Listed -> at.next
                    is PlainList.Empty, is PlainList.BlockEnded -> return count
                }
            count++
        }
    }

    /** [list] without its done streams: its first open one, each open one linked to the next open one. */
    private fun pruned(list: PlainList): PlainList {
        val first = firstOpen(list)
        var at = first
        while (true) {
            at =
                when (at) {
                    is PlainList.Listed -> {
                        val next = at.next
                        val open = firstOpen(next)
                        if (open !== next) at.next = open
                        open
                    }
                    is PlainList.Empty, is PlainList.BlockEnded -> return first
                }
        }
    }

    private fun firstOpen(list: PlainList): PlainList {
        var at = list
        while (true) {
            at =
                when (at) {
                    is PlainList.Listed -> if (at.stream.plainState() == PlainState.Done) at.next else return at
                    is PlainList.Empty, is PlainList.BlockEnded -> return at
                }
        }
    }
}
