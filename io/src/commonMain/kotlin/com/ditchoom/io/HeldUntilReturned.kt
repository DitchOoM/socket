package com.ditchoom.io

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Holds the one [T] that the block of [heldUntilReturned] opened and nobody else owns yet: call it with the thing, once. */
@InternalIoApi
class Holding<T>
    @PublishedApi
    internal constructor() {
        private var held: Any = Empty

        private object Empty

        /** From here on [value] is released if the block's answer does not reach its caller. A second one is a bug of the block, and is refused. */
        operator fun invoke(value: T) {
            if (held !== Empty) throw HeldASecondThing()
            // A null is nothing to give back.
            if (value != null) held = value
        }

        /** Calls [release] with what is held, if anything is. */
        @PublishedApi
        @Suppress("UNCHECKED_CAST") // Only a [T] is ever held.
        internal suspend fun giveBack(release: suspend (T) -> Unit) {
            val value = held
            if (value !== Empty) withContext(NonCancellable) { release(value as T) }
        }
    }

/** A block of [heldUntilReturned] opened two things: the second needs a [heldUntilReturned] of its own. */
@InternalIoApi
class HeldASecondThing : IllegalStateException()

/**
 * Runs [make], which opens something its caller must close and gives it to `hold` the moment it is made, and answers what [make]
 * answers. If that answer does not reach the caller, what was held is [release]d, once, whatever raised.
 *
 * For every `withTimeout`, `withContext` or `coroutineScope` whose block returns a socket, a connection or a listener: each runs
 * its block in a coroutine of its own, and one that is cancelled (or whose time is up) as the block returns raises instead, and
 * the block's value is dropped where nobody can close it.
 */
@InternalIoApi
suspend inline fun <T, R> heldUntilReturned(
    crossinline release: suspend (T) -> Unit,
    make: (hold: Holding<T>) -> R,
): R {
    val holding = Holding<T>()
    return try {
        make(holding)
    } catch (thrown: Throwable) {
        holding.giveBack { release(it) }
        throw thrown
    }
}
