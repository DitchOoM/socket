package com.ditchoom.socket.machine

import kotlin.concurrent.atomics.AtomicLongArray

/** Stores [value] at [index] with release ordering: earlier writes are visible to whoever reads it, with no full fence. */
internal expect fun AtomicLongArray.storeReleaseAt(
    index: Int,
    value: Long,
)
