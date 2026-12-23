package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.StreamEnd
import com.ditchoom.tcp.internal.seat.StreamEnds
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import platform.posix.getsockopt

/**
 * How a plain socket's incoming bytes ended ([StreamEnds]): its sends note a loss in [told], and a `recv` of 0 asks [read].
 *
 * A send can be parked in the ring for as long as the peer does not read, so a receive that met the end meanwhile does not wait for it
 * blindly: a socket the kernel has not taken down (any TCP state but CLOSE) was not reset, so the end is the peer's FIN. One in CLOSE
 * ends the parked send at once, and that send says which end it is.
 */
internal class LinuxStreamEnd {
    private val decided = lazy(LazyThreadSafetyMode.PUBLICATION) { CompletableDeferred<StreamEnd.Known>() }

    /** The sends' side. */
    val told = StreamEnds { known -> decided.value.complete(known) }

    /** What a `recv` of 0 on [fd] means: [TransportFailure.Closed.EndOfStream] for the peer's FIN, else how the connection was lost. */
    suspend fun read(fd: Int): TransportException =
        when (val end = told.readMetTheEnd()) {
            is StreamEnd.Known -> asFailure(end)
            is StreamEnd.NotYet -> asFailure(if (isTakenDown(fd)) decided.value.await() else told.thePeerFinished())
        }

    private fun asFailure(end: StreamEnd.Known): TransportException =
        when (end) {
            StreamEnd.Known.PeerFinished -> TransportException(TransportFailure.Closed.EndOfStream)
            is StreamEnd.Known.Lost -> end.cause
        }
}

/** Whether the kernel took the connection on [fd] down (TCP_CLOSE: a reset, a timer that gave up): its sends end at once then. */
@OptIn(ExperimentalForeignApi::class)
private fun isTakenDown(fd: Int): Boolean =
    memScoped {
        // The first octet of `struct tcp_info` is the state; the kernel copies as many octets as it is asked for.
        val state = alloc<UByteVar>()
        val length = alloc<UIntVar>()
        length.value = 1u
        getsockopt(fd, IPPROTO_TCP_LEVEL, TCP_INFO_OPTION, state.ptr, length.ptr) != 0 || state.value.toInt() == TCP_CLOSE_STATE
    }

private const val IPPROTO_TCP_LEVEL = 6
private const val TCP_INFO_OPTION = 11

/** `TCP_CLOSE` of the kernel's tcp_states.h. */
private const val TCP_CLOSE_STATE = 7
