package com.ditchoom.io

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference

/**
 * Something open on its way from who made it to who will run it: [take] gives it to exactly one caller, [drop] releases it if nobody took it.
 * Any thread, in any order, any number of times: it has one owner at each moment, and is released here at most once.
 *
 * ```kotlin skip="internal to the library"
 * val link = takeOnce(dialled) { it.close() }
 * scope.startOwed(link, begins = Begins.WhileActive, work = { link.take(got = { run(it) }, before = { }, dropped = { }) }) { … }
 * ```
 *
 * An owner that has an object of its own for it extends this class instead. Two small objects (32 B on the JVM), this and its
 * word, which holds the value itself: a take makes none.
 */
@InternalIoApi
abstract class TakeOnce<T : Any>(
    value: T,
) : Droppable {
    /** [value], or in its place who had it. */
    private val state = AtomicReference<Any>(value)

    /**
     * Releases what nobody took. It runs for a cancelled caller too, so it must end by itself (a close with its own bound).
     */
    protected abstract suspend fun onAbandoned(value: T)

    /**
     * [got] with the value, the caller's from now on and nobody else's; [before] when somebody took it before, [dropped] when it was released
     * with nobody to take it.
     */
    @Suppress("UNCHECKED_CAST") // Only [value] and Gone are ever stored.
    inline fun <R> take(
        got: (T) -> R,
        before: () -> R,
        dropped: () -> R,
    ): R =
        when (val found = leaveWith(Gone.Taken)) {
            Gone.Taken -> before()
            Gone.Dropped -> dropped()
            else -> got(found as T)
        }

    final override suspend fun drop() {
        val found = leaveWith(Gone.Dropped)
        @Suppress("UNCHECKED_CAST") // Only [value] and Gone are ever stored.
        if (found !is Gone) withContext(NonCancellable) { onAbandoned(found as T) }
    }

    /** What was here; the one who finds the value leaves [now] in its place. */
    @PublishedApi
    internal fun leaveWith(now: Gone): Any {
        val found = state.load()
        if (found is Gone) return found
        // Only the value is ever replaced, and only once: a lost exchange means that it is gone.
        return if (state.compareAndSet(found, now)) found else state.load()
    }

    override fun toString(): String = "TakeOnce(${state.load().let { if (it is Gone) it.name else "waiting" }})"
}

/** A [TakeOnce] of [value]; [onAbandoned] releases it when nobody took it. */
@InternalIoApi
inline fun <T : Any> takeOnce(
    value: T,
    crossinline onAbandoned: suspend (T) -> Unit,
): TakeOnce<T> =
    object : TakeOnce<T>(value) {
        override suspend fun onAbandoned(value: T) = onAbandoned(value)
    }

/** What a taker found in place of the value. */
@PublishedApi
internal enum class Gone { Taken, Dropped }
