package com.ditchoom.socket.machine

import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.asJavaAtomicArray

internal actual fun AtomicLongArray.storeReleaseAt(
    index: Int,
    value: Long,
) = asJavaAtomicArray().lazySet(index, value)
