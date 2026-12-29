@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.client

import kotlinx.coroutines.DisposableHandle
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The handle of a wait that is armed again each time it was met. What is met may be met on another thread before the arming that waited for
 * it has handed its handle in, so the handles come in any order: the newest stays, an older one is let go of, and so is each that comes
 * once this is disposed. The first arming, most often the only one, costs nothing beside this.
 */
internal abstract class Rearmed : DisposableHandle {
    /** The first arming's handle as it is, a later one's as [Later]. */
    private val held = AtomicReference<DisposableHandle>(NothingArmed)

    private class Later(
        val turn: Int,
        val handle: DisposableHandle,
    ) : DisposableHandle {
        override fun dispose() = handle.dispose()
    }

    /** [handle] is of the first arming. */
    protected fun armedFirst(handle: DisposableHandle) {
        if (!held.compareAndSet(NothingArmed, handle)) handle.dispose()
    }

    /** [handle] is of the [turn]th arming, from the second on. */
    protected fun armedAgain(
        turn: Int,
        handle: DisposableHandle,
    ) {
        val next = Later(turn, handle)
        while (true) {
            val now = held.load()
            if (now === Disposed || (now is Later && now.turn > turn)) return handle.dispose()
            if (held.compareAndSet(now, next)) return
        }
    }

    override fun dispose() = held.exchange(Disposed).dispose()

    private object NothingArmed : DisposableHandle {
        override fun dispose() = Unit
    }

    private object Disposed : DisposableHandle {
        override fun dispose() = Unit
    }
}
