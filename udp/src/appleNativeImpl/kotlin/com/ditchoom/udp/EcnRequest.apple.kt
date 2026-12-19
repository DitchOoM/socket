package com.ditchoom.udp

/**
 * Darwin's engine does not ask the kernel for the TOS of a received datagram, so every received mark is [com.ditchoom.io.datagram.EcnMark.Unknown],
 * as it is on the JVM and as the direct Apple paths report them: Darwin delivers the TOS as a control message of its own type that qnet does not read.
 */
internal fun askForEcn(
    fd: Int,
    family: Int,
): Boolean = false
