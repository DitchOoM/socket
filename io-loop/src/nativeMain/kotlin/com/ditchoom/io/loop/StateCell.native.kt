package com.ditchoom.io.loop

import kotlin.concurrent.AtomicReference
import com.ditchoom.io.InternalIoApi

/** Kotlin/Native has no public compare-and-set on a field, so the cell is a second object per deadline here. */
@InternalIoApi
actual abstract class StateCell {
    private lateinit var cell: AtomicReference<NodeState>

    protected actual fun setInitial(state: NodeState) {
        cell = AtomicReference(state)
    }

    protected actual fun loadState(): NodeState = cell.value

    protected actual fun swapState(
        expected: NodeState,
        new: NodeState,
    ): Boolean = cell.compareAndSet(expected, new)
}
