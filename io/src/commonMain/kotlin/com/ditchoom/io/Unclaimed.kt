package com.ditchoom.io

import com.ditchoom.io.chunk.InlineRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Word that there is something to look at, for any number of waiters. It wakes one, who looks, and who [tell]s it again when there is more than it
 * took. Word that reaches a waiter that is cancelled goes to the next one.
 *
 * It carries nothing, so nothing is lost with it: what it is about stays where it is until somebody takes it.
 */
@InternalIoApi
@OptIn(ExperimentalCoroutinesApi::class)
class News {
    @PublishedApi
    internal val word = Channel<Unit>(Channel.CONFLATED)

    /** Any thread, after what it is about is there. Word that nobody took yet is enough: whoever takes it looks after this. */
    fun tell() {
        if (word.isEmpty) word.trySend(Unit)
    }

    /**
     * Waits until it is told. The caller looks again then, before anything that can throw, and may find that another one was faster. Inline, so
     * one caller's waits share one continuation.
     */
    suspend inline fun await() {
        try {
            word.receive()
            currentCoroutineContext().ensureActive()
        } catch (left: CancellationException) {
            tell()
            throw left
        }
    }
}

/**
 * What has arrived and nobody has taken, oldest first. Each [E] has one owner at any time: this, or the taker that returned with it.
 *
 * A channel hands an element to a waiter, and one whose waiter is cancelled before it runs is dropped: `withTimeout { accept() }` in a loop loses
 * a stream now and then. Here a taker waits for [News] and then takes the element itself, so a wait that is cancelled holds nothing, and the
 * element is there for the next one, in its order.
 *
 * A taker that always finds one gives its thread up once in [InlineRun.LONGEST] takes, before it takes, so whoever accepts from here in a loop
 * keeps nobody on its thread waiting.
 *
 * What nobody ever takes stays here: an [E] that must be released has to be [take]n to its end, or belong to something that releases it.
 */
@InternalIoApi
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class Unclaimed<E : Any> {
    @PublishedApi
    internal val waiting = Channel<E>(Channel.UNLIMITED)

    @PublishedApi
    internal val news = News()

    @PublishedApi
    internal val inARow = InlineRun()

    /** Whether it is closed and everything was taken. Once it is so, it stays so. */
    val isOver: Boolean get() = waiting.isClosedForReceive

    /** Whether a taker need not wait: something is here, or it [isOver]. */
    val isReady: Boolean get() = !waiting.isEmpty

    /** Any thread. After a [close] it is not taken: the element is still the caller's. */
    fun offer(element: E): Offered {
        if (waiting.trySend(element).isFailure) return Offered.Closed
        news.tell()
        return Offered.Kept
    }

    /** Nothing comes after what is here, which can still be taken; then a [take] fails as a closed channel's does. */
    fun close() {
        waiting.close()
        news.tell()
    }

    /** As [close], and a [take] after the last one throws [cause]. */
    fun close(cause: Throwable) {
        waiting.close(cause)
        news.tell()
    }

    /** [got] with the oldest one, if one is here now; [none] if not. It never waits. */
    inline fun <R> poll(
        got: (E) -> R,
        none: () -> R,
    ): R {
        val found = waiting.tryReceive()
        return if (found.isSuccess) got(found.getOrThrow()) else none()
    }

    /**
     * Waits for the oldest one and gives it to [got]; [over] once it is closed and everything was taken. A caller that is cancelled takes none.
     * Any number of takers. Inline, so a loop of one taker waits in its own suspend frame, made once.
     */
    suspend inline fun <R> next(
        got: (E) -> R,
        over: () -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        if (inARow.turnDue()) inARow.giveTurn()
        while (true) {
            val found = waiting.tryReceive()
            if (found.isSuccess) {
                if (isReady) news.tell() // for a taker that waits beside this one
                return got(found.getOrThrow())
            }
            if (isOver) {
                news.tell()
                return over()
            }
            news.await()
        }
    }

    /** [next] that does not wait: [none] when nothing is here and more may come. */
    suspend inline fun <R> nextNow(
        got: (E) -> R,
        over: () -> R,
        none: () -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        if (inARow.turnDue()) inARow.giveTurn()
        val found = waiting.tryReceive()
        if (found.isSuccess) {
            if (isReady) news.tell() // for a taker that waits beside this one
            return got(found.getOrThrow())
        }
        if (isOver) {
            news.tell()
            return over()
        }
        return none()
    }

    /** The oldest one, once there is one. Closed and with everything taken, it throws what a closed channel does: the cause, if there is one. */
    suspend inline fun take(): E = next(got = { it }, over = { waiting.receive() })

    /**
     * Waits until [isReady], and takes nothing. For a wait with a time limit, which drops what its block answers when the time is up as it does:
     * wait inside it and take outside.
     */
    suspend inline fun awaitReady() {
        while (!isReady) news.await()
        news.tell()
    }
}

/** What became of an element given to [Unclaimed.offer]. */
@InternalIoApi
enum class Offered {
    /** It waits for a taker. */
    Kept,

    /** Nobody takes any more: it is the caller's still. */
    Closed,
}
