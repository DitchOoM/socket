package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Counts the answers to the peer's KeyUpdates that wait inside the engine for a wrap to send them. The engine is given no more records
 * once it holds [MOST]: the read waits for the answers to leave, as OpenSSL's and Go's reads do at the first, and nobody is refused for
 * it. Conscrypt, which keeps one answer for several requests and never says so, is counted by request too.
 *
 * One reader asks and waits; whoever wraps (a write, the answers' sender) says when none is left.
 */
internal class OwedAnswers {
    private val owed = AtomicInteger(0)
    private val waiting = AtomicReference<Waiting>(Waiting.Nobody)

    private sealed interface Waiting {
        data object Nobody : Waiting

        class Reader(
            val room: CompletableDeferred<Unit>,
        ) : Waiting
    }

    /** The peer asked for one more. */
    fun asked() {
        owed.incrementAndGet()
    }

    fun isFull(): Boolean = owed.get() >= MOST

    fun isAny(): Boolean = owed.get() != 0

    /** The engine holds none any more, or none will ever be sent: a read that waits goes on. */
    fun noneLeft() {
        owed.set(0)
        when (val reader = waiting.getAndSet(Waiting.Nobody)) {
            is Waiting.Reader -> reader.room.complete(Unit)
            Waiting.Nobody -> Unit
        }
    }

    /** Returns once there is room for another. */
    suspend fun awaitRoom() {
        val mine = CompletableDeferred<Unit>()
        waiting.set(Waiting.Reader(mine))
        // Asked after the wait is known: a noneLeft before this is seen here, and one after it completes the wait.
        if (isFull()) mine.await()
    }

    internal companion object {
        /**
         * How many answers may wait. It has to stay above [TlsEngineSteps.MAX_WITHOUT_DATA]: requests in a row are judged by that
         * count and never waited for here, so only requests with data between them reach this one.
         */
        const val MOST = 2 * TlsEngineSteps.MAX_WITHOUT_DATA
    }
}
