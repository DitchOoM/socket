@file:OptIn(ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/** Which HTTP versions a call may use for an origin. */
@ExperimentalHttpApi
public sealed interface Versions {
    /** Any version there is evidence the origin speaks: over TLS the server picks HTTP/2 or HTTP/1.1 (ALPN), without TLS it is HTTP/1.1. */
    public object Auto : Versions {
        override fun toString(): String = "Versions.Auto"
    }

    /**
     * HTTP/3 first, where the client has a connector for it, and as [Auto] beside it: TCP starts to connect 250 ms later, or at once when QUIC
     * failed. The first connection that is up carries the call, and the other dial is given up; no request is ever sent on both. An origin where
     * TCP was first is asked over TCP alone for the next minute, and twice as long after each further loss, an hour at most.
     *
     * It cannot be asked for without a connector: `HttpSettings.withHttp3(engine)` is the door, and it carries the engine.
     */
    @InternalHttpApi
    public object Http3First : Versions {
        override fun toString(): String = "Versions.Http3First"
    }

    /** Exactly [version]: never falls back. HTTP/2 without TLS is spoken with prior knowledge (RFC 9113 section 3.3). */
    public class Only(
        public val version: HttpVersion,
    ) : Versions {
        override fun equals(other: Any?): Boolean = other is Only && other.version == version

        override fun hashCode(): Int = version.hashCode()

        override fun toString(): String = "Versions.Only($version)"
    }
}

/**
 * What a pool may still do with a [ClientConnection]: only an [Open] one is lent. It only ever moves down this list, but for [Suspect], which
 * a sign of life makes [Open] again.
 */
@InternalHttpApi
public sealed interface ConnectionStanding {
    /** It takes new calls. One that finds every stream running waits inside the connection for the next free one. */
    public object Open : ConnectionStanding {
        override fun toString(): String = "ConnectionStanding.Open"
    }

    /**
     * Calls on it ended without a word from the peer for longer than it is given, and it has been asked for a sign of life: the path may be
     * dead with nothing to say so. No call is put on it meanwhile, and none needs to go elsewhere before [worthWaiting]: a healthy peer
     * answers within a round trip. The calls it carries go on; without an answer in time it ends.
     */
    public class Suspect(
        /** The time, on the connection's clock, after which a new call is better off on another connection. */
        public val worthWaiting: Nanos,
    ) : ConnectionStanding {
        override fun toString(): String = "ConnectionStanding.Suspect"
    }

    /** It takes no new call (a GOAWAY either way, no stream ids left); the calls it carries go on. */
    public object Draining : ConnectionStanding {
        override fun toString(): String = "ConnectionStanding.Draining"
    }

    /** It is over, for [why]; every call it carried heard its own end first. */
    public class Ended(
        public val why: Failure,
    ) : ConnectionStanding {
        override fun toString(): String = "ConnectionStanding.Ended($why)"
    }
}

/**
 * What one call on a [ClientConnection] hears, on the connection's lane: [started] at most once, then what [ResponseEvents] says. The last
 * event is exactly one of [ended] and [notProcessed], whatever happens to the connection.
 */
@InternalHttpApi
public interface CallEvents : ResponseEvents<ReceivedHead> {
    /** The call has its stream: from here its request goes out as the connection can write it. */
    public fun started()

    /**
     * The transport took more of this call's request (or of what stands before it in the connection's own output). It is the one progress
     * of an upload: a connection tells it as the bytes go, never for a piece it only took over, so a large body in one buffer that is still
     * moving is told of many times, and one the peer does not take is not.
     */
    public fun requestMoved()

    /** The transport took the last byte of this call's request that will go: from now on only the peer is waited for. At most once. */
    public fun requestLeft()

    /**
     * Instead of [requestLeft]: the peer stopped taking this call's content, with [code] (HTTP/3's STOP_SENDING). No more of it goes, and
     * only the peer is waited for: its answer, or its reset, says what became of the call. At most once.
     */
    public fun requestStopped(code: EndCode)

    /**
     * Instead of [ended]: the peer certainly did not act on the request, so it may be sent again whatever its method. [why] is
     * [NotProcessed] when another connection may carry it (this one closed before the head left, a GOAWAY below its stream, REFUSED_STREAM,
     * H3_REQUEST_REJECTED), or an [HttpFailure] when no connection of this version can (a field it may not carry).
     */
    public fun notProcessed(why: Failure)
}

/** A call as the side that began it holds it. Any thread; never suspends. */
@InternalHttpApi
public interface BegunCall {
    /** The request content has something new to offer: the connection asks it ([MessageContent.writeTo]) on its next turn. */
    public fun contentReady()

    /**
     * The caller left: a stream still running is reset (CANCEL), one still waiting for a stream never starts. The last event of the call
     * still comes. Safe to call twice, and after the end.
     */
    public fun leave()
}

/**
 * One connection that carries many calls at once (HTTP/2, HTTP/3), as the pool holds it: dialled, its handshake done. Every function may be
 * called from any thread. [ClientLane] is the same connection seen from inside its lane, which is what `HttpClientContract` runs.
 *
 * What an end cut is told by the calls themselves: each hears [CallEvents.ended] or [CallEvents.notProcessed] before [awaitEnd] returns.
 */
@InternalHttpApi
public interface ClientConnection {
    /** The version this connection speaks. */
    public val version: HttpVersion

    /**
     * Whether it takes new calls. When a call hears its last event because the connection is going, this says so already: the caller's next
     * step is to ask for another. A call begun as this changes is not lost: it hears [CallEvents.notProcessed].
     */
    public val standing: ConnectionStanding

    /**
     * The peer's time at [now]: [now] less all the time this side gave it no room on the connection, because of what the calls' readers had
     * not read. It stands still while the peer is held back so, which is no silence of the peer's, whichever call waits; how long a call was
     * without a word is the difference of two of these.
     */
    public fun peersTime(now: Nanos): Nanos = now

    /** Whether the peer has room now: while it has none, [peersTime] stands still. */
    public fun givesRoom(): Boolean = true

    /** Waits while [standing] is [ConnectionStanding.Suspect]. A connection that never is has nothing to wait for. */
    public suspend fun awaitSign(): Unit = Unit

    /**
     * [then] runs once this connection is to begin nothing new though it takes calls: its network lies beside a VPN that came up, and new calls belong
     * in there. Now if that is so already; on any thread, and it must not wait. The calls it carries go on. A connection that can move into the VPN
     * never says it: while it is not there yet its [standing] is [ConnectionStanding.Draining].
     */
    public fun whenOutlived(then: () -> Unit): Unit = Unit

    /**
     * Asks for one call of [request] with [content] ([MessageContent.None] for none). Whatever comes of it, a refusal too, comes to [events].
     * Never blocks: a call the connection has no stream for yet waits in it. [request] always has one `Host` field, the origin's authority.
     */
    public fun begin(
        request: RequestHead,
        content: MessageContent,
        events: CallEvents,
    ): BegunCall

    /**
     * After [BegunCall.leave]: the connection may still have a piece of [lent], the content of that call, on its way, and its owner wants it
     * back. What is owed of it goes out from a copy, which does not wait for the peer; a connection that sends from its own memory has none.
     */
    public fun letGo(lent: ReadBuffer)

    /** Says goodbye: no new call from now on; returns once the calls in flight ended and the link is closed. Cancelled, the goodbye stands. */
    public suspend fun drain()

    /** Cuts the link now, the calls in flight with it. Does not wait: [awaitEnd] does. */
    public fun abort()

    /** Waits until the connection is over, however that came, and answers why. */
    public suspend fun awaitEnd(): Failure
}

/** Dials [ClientConnection]s of the one [version] it makes: where HTTP/3 plugs into the client. */
@InternalHttpApi
public interface ClientConnector {
    /** The version of every connection it makes. */
    public val version: HttpVersion

    /** A connection to [origin], its handshake done, or why there is none. */
    public suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent>
}
