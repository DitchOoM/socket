package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** One socket of a loop in the process's count ([SeatedDescriptor.heldNow]), whose descriptor its own transport keeps. Each step once. */
@InternalIoApi
class CountedSocket {
    init {
        Census.held.addAndFetch(1)
    }

    fun closeBegins() = Census.closes.begun()

    /** The descriptor is closed. */
    fun closed() {
        Census.held.addAndFetch(-1)
        Census.closes.ended()
    }
}
