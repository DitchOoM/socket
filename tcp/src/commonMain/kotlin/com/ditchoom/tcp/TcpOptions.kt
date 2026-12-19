package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.transport.IoTuning

/** A TCP socket option [IoTuning] can turn on. */
enum class TcpOption {
    /** TCP_NODELAY: Nagle's algorithm off. */
    NoDelay,

    /** SO_KEEPALIVE. */
    KeepAlive,

    /** SO_REUSEADDR. */
    ReuseAddress,
}

/** The size of a kernel socket buffer: the system's ([System]), or [Bytes]. */
sealed interface KernelBuffer {
    /** Left as the system sizes it. */
    data object System : KernelBuffer

    /** Set to [size] bytes; the kernel may round or cap it. */
    @ConsistentCopyVisibility
    data class Bytes internal constructor(
        val size: ByteCount,
    ) : KernelBuffer
}
