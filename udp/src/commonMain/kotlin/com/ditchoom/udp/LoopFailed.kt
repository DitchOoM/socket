package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.transport.ExperimentalDatagramApi

/** The loop the channel was seated on stopped: [cause] is why. Reported as a receive's close reason. */
@ExperimentalDatagramApi
internal class LoopFailed(
    val cause: Throwable,
) : DatagramCloseReason {
    override fun toString(): String = "LoopFailed($cause)"
}
