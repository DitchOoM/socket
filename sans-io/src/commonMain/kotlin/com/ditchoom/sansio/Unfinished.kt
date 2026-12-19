@file:OptIn(ExperimentalSansIoApi::class)

// The package stays `com.ditchoom.transport`, where these were declared: the transports' owners (root module) and every
// protocol's own `Unfinished` (tcp, quic, udp, http-core) name them, and http-core cannot see the root module.

package com.ditchoom.transport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Where

/**
 * One connection, server or link that ended with something missing. Each protocol has its own type, in its own module and
 * worded in its own delivery type (`TcpDelivery`, `QuicStreamDelivery`), so a TCP ack never makes an MQTT message acked.
 */
public interface Unfinished {
    public val at: Where.Link
    public val why: UnfinishedWhy

    /**
     * Puts what this one left, in its own typed parts (counts, per-stream and per-request splits), where an observer's fact
     * writes it. [at] and [why] are written by the fact that carries it; nothing is built unless somebody watches.
     */
    public fun describe(out: FactWriter)
}

/** Why something was left. */
public sealed interface UnfinishedWhy {
    /** The graceful limit passed first. */
    public object LimitReached : UnfinishedWhy {
        override fun toString(): String = "LimitReached"
    }

    /** An immediate shutdown overtook a graceful one. */
    public object Overtaken : UnfinishedWhy {
        override fun toString(): String = "Overtaken"
    }

    /** Asked to end immediately. */
    public object Immediate : UnfinishedWhy {
        override fun toString(): String = "Immediate"
    }

    /** A throw cut it (`OnThrow.Cut`). */
    public object Cut : UnfinishedWhy {
        override fun toString(): String = "Cut"
    }

    /** The peer or the network ended it first, as [end] says. */
    public class PeerGone(
        public val end: End,
    ) : UnfinishedWhy {
        override fun equals(other: Any?): Boolean = other is PeerGone && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "PeerGone($end)"
    }

    /** The close itself failed, as [failure] says; the rest still closed. */
    public class CloseFailed(
        public val failure: Failure,
    ) : UnfinishedWhy {
        override fun equals(other: Any?): Boolean = other is CloseFailed && other.failure == failure

        override fun hashCode(): Int = failure.hashCode()

        override fun toString(): String = "CloseFailed($failure)"
    }
}
