package com.ditchoom.transport

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** What [heldUntilReturned] holds of a [T] nobody else owns yet. */
private sealed interface Held<out T> {
    data object Nothing : Held<kotlin.Nothing>

    class Made<T>(
        val value: T,
    ) : Held<T>
}

/**
 * Runs [make], which opens something its caller must close and gives it to `hold` the moment it is made, and answers what [make]
 * answers. If that answer does not reach the caller, what was held is [release]d, once, whatever raised.
 *
 * For every `withTimeout`, `withContext` or `coroutineScope` whose block returns a socket, a connection or a listener: each runs
 * its block in a coroutine of its own, and one that is cancelled (or whose time is up) as the block returns raises instead, and
 * the block's value is dropped where nobody can close it.
 */
@InternalSocketApi
suspend fun <T, R> heldUntilReturned(
    release: suspend (T) -> Unit,
    make: suspend (hold: (T) -> Unit) -> R,
): R {
    var held: Held<T> = Held.Nothing
    try {
        return make { held = Held.Made(it) }.also { held = Held.Nothing }
    } finally {
        when (val left = held) {
            is Held.Made -> withContext(NonCancellable) { release(left.value) }
            Held.Nothing -> Unit
        }
    }
}
