@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** Where a connection's socket stands: none yet, a dial that waits, the [ClaimedSocket] itself, or ended. */
internal interface ClaimState

/** A socket a [SocketClaim] can hold. It is its own state, so that an open connection keeps no object beside it. */
internal interface ClaimedSocket : ClaimState

private data object NoSocketYet : ClaimState

private class Dialing(
    val cut: () -> Unit,
) : ClaimState

private class Ended(
    val end: SocketClaim.End<*>,
) : ClaimState

/**
 * Which socket a connection has: a dial or an accept [give]s it one, a close or a reset [end]s it. Each is one step that says what it found, so
 * of a dial that ends beside a close exactly one has the socket to close: the close, when the socket came first, else the dial. Whoever ends
 * the connection gets the socket from here, never from a look made before. An end that comes while the dial still waits ends that wait
 * ([dials]), and one that comes between the socket and the opener's return is seen by the opener ([opened]).
 *
 * A value over its one cell: a connection that is open pays the cell and nothing more.
 */
@JvmInline
internal value class SocketClaim<S : ClaimedSocket> private constructor(
    private val now: AtomicReference<ClaimState>,
) {
    constructor() : this(AtomicReference(NoSocketYet))

    /** What an [end] found. */
    sealed interface End<out S : Any> {
        /** No socket, and none will come: a dial that ends from now on closes its own. */
        data object NoSocket : End<Nothing>

        sealed interface OfSocket<S : Any> : End<S> {
            val socket: S
        }

        /** This caller ended it. */
        class First<S : Any>(
            override val socket: S,
        ) : OfSocket<S>

        /** Another ended it before. */
        class Again<S : Any>(
            override val socket: S,
        ) : OfSocket<S>
    }

    /** Whose a socket is after it was offered. */
    enum class Given { ToTheConnection, TooLate }

    val isOpen: Boolean get() = now.load() is ClaimedSocket

    /** Whether no socket came and no end either. */
    val isUnconnected: Boolean get() = now.load().let { it === NoSocketYet || it is Dialing }

    /** A dial begins its wait, the first or one after a dial that failed: an [end] before the socket is [give]n runs [cut]. [Given.TooLate]: it ended already. */
    fun dials(cut: () -> Unit): Given = whileUnconnected(Dialing(cut))

    /** Once: [socket] is the connection's, or, when it ended meanwhile, still the caller's to close. */
    fun give(socket: S): Given = whileUnconnected(socket)

    private fun whileUnconnected(then: ClaimState): Given {
        while (true) {
            val seen = now.load()
            if (seen !== NoSocketYet && seen !is Dialing) return Given.TooLate
            if (now.compareAndSet(seen, then)) return Given.ToTheConnection
        }
    }

    /**
     * The opener's last step, after all it set up on the socket: the connection is handed over open, or it ended meanwhile, and what was set up is
     * still the opener's to end. A step, not a look: an [end] after it finds what the opener wrote before it.
     */
    fun opened(): Given {
        while (true) {
            val seen = now.load()
            if (seen !is ClaimedSocket) return Given.TooLate
            if (now.compareAndSet(seen, seen)) return Given.ToTheConnection
        }
    }

    /** Any thread, any number of times: no socket is taken from now on. */
    @Suppress("UNCHECKED_CAST") // only [give] puts a socket in the cell, and it takes an S
    fun end(): End<S> {
        while (true) {
            when (val seen = now.load()) {
                is Ended -> return seen.end as End<S>
                is ClaimedSocket -> if (now.compareAndSet(seen, Ended(End.Again(seen as S)))) return End.First(seen)
                else ->
                    if (now.compareAndSet(seen, Ended(End.NoSocket))) {
                        if (seen is Dialing) seen.cut()
                        return End.NoSocket
                    }
            }
        }
    }
}
