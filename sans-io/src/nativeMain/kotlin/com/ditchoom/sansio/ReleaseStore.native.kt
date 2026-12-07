package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicLongArray

internal actual fun AtomicLongArray.storeReleaseAt(
    index: Int,
    value: Long,
) = storeAt(index, value)
