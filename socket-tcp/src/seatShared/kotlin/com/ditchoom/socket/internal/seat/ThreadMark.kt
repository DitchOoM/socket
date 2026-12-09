package com.ditchoom.socket.internal.seat

/** A thread's identity, taken on the thread and compared on any: the owner of a thread-confined structure. */
internal expect class ThreadMark {
    val name: String

    /** Whether the calling thread is the one this was taken on. */
    val isCurrent: Boolean

    companion object {
        /** The calling thread's. */
        fun ofCurrent(): ThreadMark
    }
}
