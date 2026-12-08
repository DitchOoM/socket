package com.ditchoom.socket.quic.core.loop

/**
 * The loops a client connection runs on: the process's shared set, which the setup lane makes on the first connect and
 * keeps, or a [LoopSet] of the caller's own.
 */
internal sealed interface Loops {
    /** The process's shared client loops, made and kept by the setup lane. */
    data object Shared : Loops
}
