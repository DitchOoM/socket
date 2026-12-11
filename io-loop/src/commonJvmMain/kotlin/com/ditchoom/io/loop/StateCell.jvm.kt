package com.ditchoom.io.loop

import java.util.concurrent.atomic.AtomicReference
import com.ditchoom.io.InternalIoApi

@InternalIoApi
actual abstract class StateCell : AtomicReference<NodeState>() {
    protected actual fun setInitial(state: NodeState) {
        set(state)
    }

    protected actual fun loadState(): NodeState = get()

    protected actual fun swapState(
        expected: NodeState,
        new: NodeState,
    ): Boolean = compareAndSet(expected, new)
}
