package com.ditchoom.http.serving

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.server.Http1ServedOptions
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.positiveWait
import com.ditchoom.io.Deadline
import kotlinx.coroutines.CoroutineDispatcher

/**
 * What a server for HTTP/1.1 and HTTP/2 ([bindHttp]) is told: what the two versions share (how long a handler's read of a request's content waits,
 * [readPolicy], how long its write waits, [writePolicy], how long a client may take nothing at all, [writeWait], where connections are pumped,
 * [dispatcher]), and what each has alone, [http1] and [http2]. Handlers run on the config's workers
 * ([com.ditchoom.transport.TransportConfig.withWorkers]). Built from [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class HttpServerOptions private constructor(
    /** HTTP/1.1's own bounds. In clear text its `idleWait` and `headWait` also bound the first bytes of a connection, which say the version. */
    public val http1: H1ServerSettings,
    /** What the server advertises on an HTTP/2 connection, and the bounds it keeps there. */
    public val http2: H2ServerSettings,
    /** For both versions, as [Http2ServerOptions.readPolicy]. */
    public val readPolicy: Deadline,
    /** For both versions, as [Http2ServerOptions.writePolicy]. */
    public val writePolicy: Deadline,
    /** For both versions, as [Http2ServerOptions.writeWait]. */
    public val writeWait: Deadline,
    /** For both versions, as [Http2ServerOptions.dispatcher]. */
    public val dispatcher: CoroutineDispatcher,
    /** HTTP/2's idle wait, as [Http2ServerOptions.idleWait]; HTTP/1.1's is [H1ServerSettings.idleWait]. [withIdleWait] sets both. */
    public val http2IdleWait: Deadline,
) {
    public fun withHttp1(settings: H1ServerSettings): HttpServerOptions = copy(http1 = settings)

    public fun withHttp2(settings: H2ServerSettings): HttpServerOptions = copy(http2 = settings)

    public fun withReadPolicy(policy: Deadline): HttpServerOptions = copy(readPolicy = policy)

    public fun withWritePolicy(policy: Deadline): HttpServerOptions = copy(writePolicy = policy)

    /** @throws com.ditchoom.http.WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withWriteWait(wait: Deadline): HttpServerOptions = copy(writeWait = positiveWait(wait))

    /** These options with [dispatcher]. A thread of your own is closed after the server: what waits on a closed one may never go on. */
    public fun withDispatcher(dispatcher: CoroutineDispatcher): HttpServerOptions = copy(dispatcher = dispatcher)

    /** How long a connection of either version may carry no request. @throws com.ditchoom.http.WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withIdleWait(wait: Deadline): HttpServerOptions = copy(http1 = http1.withIdleWait(wait), http2IdleWait = positiveWait(wait))

    /** HTTP/2's alone, where the two versions are to differ; HTTP/1.1's is set in [http1]. As [withIdleWait]. */
    public fun withHttp2IdleWait(wait: Deadline): HttpServerOptions = copy(http2IdleWait = positiveWait(wait))

    internal fun forHttp1() = Http1ServedOptions(http1, ServingOptions(readPolicy, writePolicy, writeWait, dispatcher))

    internal fun forHttp2() = Http2ServerOptions(http2, readPolicy, writePolicy, writeWait, dispatcher, http2IdleWait)

    private fun copy(
        http1: H1ServerSettings = this.http1,
        http2: H2ServerSettings = this.http2,
        readPolicy: Deadline = this.readPolicy,
        writePolicy: Deadline = this.writePolicy,
        writeWait: Deadline = this.writeWait,
        dispatcher: CoroutineDispatcher = this.dispatcher,
        http2IdleWait: Deadline = this.http2IdleWait,
    ) = HttpServerOptions(http1, http2, readPolicy, writePolicy, writeWait, dispatcher, http2IdleWait)

    override fun toString(): String =
        "HttpServerOptions($http1, $http2, readPolicy=$readPolicy, writePolicy=$writePolicy, writeWait=$writeWait, http2IdleWait=$http2IdleWait)"

    public companion object {
        /** [H1ServerSettings.Default], and all that [Http2ServerOptions.Default] says. */
        public val Default: HttpServerOptions =
            with(Http2ServerOptions.Default) {
                HttpServerOptions(H1ServerSettings.Default, settings, readPolicy, writePolicy, writeWait, dispatcher, idleWait)
            }
    }
}
