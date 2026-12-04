package com.ditchoom.socket.quic.core.udp

/** A send queue's writer for values: not made until its first value, then the one writer of its scheme for every value after. */
internal sealed interface ValueWriter {
    data object Unmade : ValueWriter
}
