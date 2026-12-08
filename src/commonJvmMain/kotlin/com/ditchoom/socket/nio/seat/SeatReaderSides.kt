@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.resumeOffThisThread
import kotlinx.coroutines.CancellableContinuation
import java.io.IOException
import java.nio.ByteBuffer

/** A non-blocking read of the seat's channel: bytes read, 0 when none are there, -1 at the end of the stream. */
internal fun interface ChannelRead {
    @Throws(IOException::class)
    fun read(into: ByteBuffer): Int
}

/** Whether a read that does not wait has just found the channel empty. */
internal enum class Looked { NotYet, FoundNothing }

/** A look at the channel found its end: the reader's state says which. */
internal object Moved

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
