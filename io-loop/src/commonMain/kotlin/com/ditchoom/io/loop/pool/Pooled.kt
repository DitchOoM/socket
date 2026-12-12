package com.ditchoom.io.loop.pool

import com.ditchoom.io.InternalIoApi

/** What [FixedPool.tryTake] gives: one of the pool's items, which is its own answer, or [Empty]. */
@InternalIoApi
sealed interface Taken {
    data object Empty : Taken
}

/** An item of one [FixedPool]. [index] is its place in that pool. */
@InternalIoApi
abstract class Pooled(
    val index: Int,
) : Taken
