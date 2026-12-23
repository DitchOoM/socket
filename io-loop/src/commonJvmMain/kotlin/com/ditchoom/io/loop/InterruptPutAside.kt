package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * Runs [call], one non-blocking call on a NIO channel, with this thread's interrupt put aside and given back after it.
 *
 * Android's channels close themselves when a thread whose interrupt flag is set reads, writes or accepts, non-blocking or not
 * (libcore's `SocketChannelImpl`, `ServerSocketChannelImpl` and `DatagramChannelImpl` call `begin()` each time; the JDK does since 11
 * only for a blocking channel). The calls run on the caller's thread, so an interrupt meant for the caller's own work would end a
 * connection that others use. The call waits for nothing, so there is nothing to interrupt; the caller finds its flag as it left it.
 *
 * An interrupt that arrives inside the call itself still closes the channel on Android.
 */
@InternalIoApi
inline fun <R> interruptPutAside(call: () -> R): R {
    val interrupted = Thread.interrupted()
    try {
        return call()
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
