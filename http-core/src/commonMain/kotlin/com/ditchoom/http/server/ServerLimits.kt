package com.ditchoom.http.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.sansio.LimitOutOfRange

/**
 * How much of one request an HTTP server takes before its handler does, whatever version it speaks. Built from [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class ServerLimits private constructor(
    /** The bounds on a request's head, and on its trailers. A request past them is refused in its version's words, and HTTP/2 and HTTP/3 advertise the size. */
    public val head: HeadLimits,
    /**
     * How much of a request's body the client may have sent that the handler has not read. Then the client waits, and goes on as the handler reads: a body of
     * any size is served. What a handler took is its own and not counted, so a read of the whole body (`retainAll`, `readAll`) has the limit it names.
     *
     * Each version slows the client in its way. HTTP/1.1 stops reading the connection. HTTP/2 gives each stream a window of this size. HTTP/3 does too, and
     * QUIC widens it while the handler keeps up. An app's own `TransportConfig.heldBytes`, or for HTTP/3 its own QUIC flow control, comes first.
     */
    public val unreadBody: ByteCount,
) {
    public fun withHead(limits: HeadLimits): ServerLimits = ServerLimits(limits, unreadBody)

    /** @throws LimitOutOfRange when [bytes] is less than 1 KiB, which is room for a request to go on in every version, or more than 2^31−1. */
    public fun withUnreadBody(bytes: ByteCount): ServerLimits {
        if (bytes < 1.KiB || bytes > Int.MAX_VALUE.bytes) throw LimitOutOfRange(HttpLimit.UnreadBodyBytes, bytes.inWholeBytes)
        return ServerLimits(head, bytes)
    }

    override fun toString(): String = "ServerLimits($head, unreadBody=$unreadBody)"

    public companion object {
        /** [HeadLimits.Default], and 1 MiB of a body that is not read. */
        public val Default: ServerLimits = ServerLimits(HeadLimits.Default, 1.MiB)
    }
}
