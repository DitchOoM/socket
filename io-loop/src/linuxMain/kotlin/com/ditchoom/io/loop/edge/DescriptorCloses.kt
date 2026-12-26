package com.ditchoom.io.loop.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Census
import kotlinx.coroutines.flow.first

/** Suspends until every close of a seated descriptor that began has ended. One nobody closed does not hold this up; a goodbye is bounded by its own limit. */
@InternalIoApi
suspend fun awaitDescriptorClosesEnded() {
    Census.closes.underWay.first { it <= 0 }
}
