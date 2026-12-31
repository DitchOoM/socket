@file:MustUseReturnValues

package com.ditchoom.http.h2.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.client.defaultPump
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.positiveWait
import com.ditchoom.http.server.HttpServer
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One request of an HTTP/2 server and the answer to it: the [com.ditchoom.http.server.ServerExchange] every HTTP version shares, and what
 * only a stream has. A handler returns the [Responded] its answer gave; RST_STREAM ends both directions (RFC 9113 sections 5.1 and 6.4), so
 * [reset] is here and not on the response body.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http2ServerExchange : ServerExchange {
    /** The stream's id on the connection. */
    public val stream: H2Stream

    /** What the request asked for: plain, CONNECT, or an extended CONNECT (RFC 8441) when the server enabled it. */
    public val kind: RequestKind

    /** RST_STREAM([code]) instead of an answer (REFUSED_STREAM tells the client the request was never processed). Never suspends; the first end wins. */
    public fun reset(code: H2StreamCode): Responded

    /**
     * Answers with [head] and leaves the content to the caller: the stream stays open in both directions until it is ended or reset (an
     * extended CONNECT tunnel, RFC 8441). For the library's own tunnel module: a handler answers with [respond].
     */
    @InternalHttpApi
    public suspend fun answerStreaming(head: ResponseHead): StreamedAnswer
}

/** How a server's connections carry HTTP/2: TLS with ALPN `h2`, or cleartext with prior knowledge (RFC 9113 section 3.3). No `h2c` upgrade: RFC 9113 section 3.1 deprecates it. */
@ExperimentalHttpApi
public sealed interface Http2Security {
    /** TLS with [config]; `h2` is offered through ALPN whatever [config] lists. */
    public class Tls(
        public val config: TlsServerConfig,
    ) : Http2Security {
        override fun toString(): String = "Http2Security.Tls"
    }

    /** No TLS: a client that knows the server speaks HTTP/2 sends the connection preface at once. */
    public object Cleartext : Http2Security {
        override fun toString(): String = "Http2Security.Cleartext"
    }
}

/**
 * What an HTTP/2 server connection is told: the protocol's [settings] (what it advertises, and the bounds it keeps), how long a handler's
 * read of a request's content waits ([readPolicy]) and a write of a response for the peer's window ([writePolicy]), how long a client may take nothing at all ([writeWait]), where the
 * connection is pumped ([dispatcher], never a main dispatcher) and where handlers run ([workers]). Built from [Default] with one `with…`
 * per field.
 */
@ExperimentalHttpApi
public class Http2ServerOptions private constructor(
    public val settings: H2ServerSettings,
    /**
     * How long a handler's read of the request's content waits at most, in all for that read, whichever way the content is read: a policy of
     * the read's own shortens it and does not lengthen it. Past it a `read` answers [com.ditchoom.outcome.DeadlinePassed], and what goes on to the
     * content's end (`readEach`, `readAll`, `retainAll`), whose every piece is a read, ends with [com.ditchoom.outcome.End.Lost]; what the handler
     * makes of that is its answer. Sixty seconds by default, as the `contentWait` of an HTTP/1.1 and an HTTP/3 server. A handler whose clients
     * may be silent for longer (a stream both sides keep open) needs a longer one here, or [Deadline.UntilClosed] for no bound at all. A tunnel's
     * bytes are not a request's content and have no limit from here.
     */
    public val readPolicy: Deadline,
    /**
     * How long one write of a handler's may wait for the client's window, however much of it went out meanwhile. [Deadline.UntilClosed] by
     * default: a client that takes the content slowly is served to the end. [writeWait] ends one that takes nothing.
     */
    public val writePolicy: Deadline,
    /**
     * How long a client may take not one byte of what waits to be sent to it: past it the connection is reset, every handler on it ends, its
     * writes answering [com.ditchoom.http.h2.H2Violation.Abuse.SendStall], and the observer hears [com.ditchoom.http.h2.H2Flooded]. Any progress begins the wait anew, so
     * it is no limit for a response. Sixty seconds by default, as the `writeWait` of an HTTP/3 server; [Deadline.UntilClosed] never ends one.
     *
     * Progress is read from the system's own count on Linux, Android and the JVM. On Apple, on Node and on the JVM of Windows it is seen by pieces
     * of up to 64 KiB, so there a client that takes less than about a kilobyte a second needs a longer wait.
     */
    public val writeWait: Deadline,
    /**
     * Where the connection is pumped, and where its lane runs. The default, on the JVM and Android, is the library's pump threads, one per
     * connection for life; elsewhere `Dispatchers.Default`, one task at a time.
     */
    public val dispatcher: CoroutineDispatcher,
    /** Where handlers run: suspend code never runs on the connection's thread. `Dispatchers.Default` by default. */
    public val workers: CoroutineDispatcher,
    /** How long a connection may carry no exchange (no request head arrived, or every stream ended) before the server says goodbye to it. [Deadline.UntilClosed]: never. */
    public val idleWait: Deadline,
) {
    public fun withSettings(settings: H2ServerSettings): Http2ServerOptions = copy(settings = settings)

    public fun withReadPolicy(policy: Deadline): Http2ServerOptions = copy(readPolicy = policy)

    public fun withWritePolicy(policy: Deadline): Http2ServerOptions = copy(writePolicy = policy)

    /** @throws com.ditchoom.http.WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withWriteWait(wait: Deadline): Http2ServerOptions = copy(writeWait = positiveWait(wait))

    /** These options with [dispatcher]. A thread of your own is closed after the server: what waits on a closed one may never go on. */
    public fun withDispatcher(dispatcher: CoroutineDispatcher): Http2ServerOptions = copy(dispatcher = dispatcher)

    public fun withIdleWait(wait: Deadline): Http2ServerOptions = copy(idleWait = wait)

    public fun withWorkers(workers: CoroutineDispatcher): Http2ServerOptions = copy(workers = workers)

    private fun copy(
        settings: H2ServerSettings = this.settings,
        readPolicy: Deadline = this.readPolicy,
        writePolicy: Deadline = this.writePolicy,
        writeWait: Deadline = this.writeWait,
        dispatcher: CoroutineDispatcher = this.dispatcher,
        workers: CoroutineDispatcher = this.workers,
        idleWait: Deadline = this.idleWait,
    ): Http2ServerOptions = Http2ServerOptions(settings, readPolicy, writePolicy, writeWait, dispatcher, workers, idleWait)

    override fun toString(): String =
        "Http2ServerOptions($settings, readPolicy=$readPolicy, writePolicy=$writePolicy, writeWait=$writeWait)"

    public companion object {
        /** [H2ServerSettings.Default], sixty seconds for a read of a request's content, no bound on a write's wait, sixty seconds for a client that takes nothing, the library's pump, handlers on `Dispatchers.Default`, two minutes of idleness. */
        public val Default: Http2ServerOptions =
            Http2ServerOptions(
                H2ServerSettings.Default,
                Deadline.Within(60.seconds),
                Deadline.UntilClosed,
                Deadline.Within(60.seconds),
                defaultPump(),
                Dispatchers.Default,
                Deadline.Within(2.minutes),
            )
    }
}

/**
 * An HTTP/2 server bound to [port]: a handle that belongs to the owner that bound it, so that owner's shutdown stops it accepting and ends
 * every connection with the two-step GOAWAY. Its connections are one group: [drain] ends them spread over a time, for a rolling deploy.
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http2Server : HttpServer {
    /**
     * Ends every connection this server accepted gracefully, spread evenly over [over] (oldest first), each within [each]'s limit: the
     * new version takes new connections while the old one finishes its streams. Stops accepting first.
     */
    public suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful = Shutdown.Graceful(),
    ): ShutdownReport
}
