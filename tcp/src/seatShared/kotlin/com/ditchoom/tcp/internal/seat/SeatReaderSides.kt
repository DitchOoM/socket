@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.transport.PlatformIOException
import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation

/**
 * A non-blocking read of the seat's socket into [into]'s write window: bytes read, 0 when none are there, -1 at the end of
 * the stream. A failure of the socket is thrown as a [PlatformIOException]; the OS's own exception stops at the actual.
 */
internal fun interface ChannelRead {
    @Throws(PlatformIOException::class)
    fun read(into: PlatformBuffer): Int
}

/** Whether a read that does not wait has just found the channel empty. */
internal enum class Looked { NotYet, FoundNothing }

/** The seat's side of read interest: turns it on, on the loop. */
internal fun interface ReadInterest {
    fun armRead()
}

/** How the loop (or a close) wakes a waiting reader: [OffThisThread] everywhere but in a model checker. */
internal fun interface Wake {
    fun wake(reader: CancellableContinuation<Unit>)

    /** The reader's code never runs on the waking thread (the loop's, or a closer's). */
    object OffThisThread : Wake {
        override fun wake(reader: CancellableContinuation<Unit>) = reader.resumeOffThisThread(Result.success(Unit))
    }
}
