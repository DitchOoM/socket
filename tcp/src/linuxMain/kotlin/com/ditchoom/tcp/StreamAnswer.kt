package com.ditchoom.tcp

import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.EWOULDBLOCK

/**
 * What a send or a receive on an open connection that answered `-errno` means: ask [Again], or the call [Ended]. The one place that decides
 * it ([of]). Only an [Ended] becomes a failure ([sendFailure], [receiveFailure]), so a call that meets [Again] has to go on.
 */
internal sealed interface StreamAnswer {
    /** No byte moved and the connection stands: the same call is made again after a wait ([SendRoom], [receiveAgain]). */
    enum class Again : StreamAnswer {
        /**
         * EAGAIN: the socket has no room, or no bytes, now. The ring answers it too, for a non-blocking descriptor: it does not always wait
         * for room itself.
         */
        NotReady,

        /**
         * EINTR: a signal ended the kernel's wait before a byte moved. Where our own cancel sent it, the next call says why: a closed
         * descriptor refuses it, and a deadline's is [com.ditchoom.io.loop.uring.RingCompletion.DeadlineExpired], not an errno.
         */
        Interrupted,

        /** ENOBUFS, ENOMEM: the kernel had no memory for the call, before it touched the stream. It says nothing about the peer. */
        Shortage,
    }

    /**
     * Any other [errno]: the connection's end, this side's close, or a call that is wrong however often it is made. Only [of] makes one, so an
     * errno that means [Again] is never an end.
     */
    class Ended private constructor(
        val errno: Int,
    ) : StreamAnswer {
        internal companion object {
            fun unlessAgain(errno: Int): StreamAnswer =
                when (errno) {
                    EAGAIN, EWOULDBLOCK -> Again.NotReady
                    EINTR -> Again.Interrupted
                    ENOBUFS, ENOMEM -> Again.Shortage
                    else -> Ended(errno)
                }
        }
    }

    companion object {
        /** Whether a call that answered [result] found the kernel short of memory. */
        fun isShortage(result: Int): Boolean = result < 0 && of(-result) == Again.Shortage

        fun of(errno: Int): StreamAnswer = Ended.unlessAgain(errno)
    }
}
