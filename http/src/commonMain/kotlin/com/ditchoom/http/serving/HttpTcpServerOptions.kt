package com.ditchoom.http.serving

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.defaultPump
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.server.HttpServerOptions
import kotlinx.coroutines.CoroutineDispatcher

/**
 * What an HTTP server on TCP is told: [shared], what every version has, and on top what HTTP/1.1 and HTTP/2 have alone and where connections are pumped. Made
 * from [HttpServerOptions] by [withHttp1], [withHttp2] and [withDispatcher], for [bindHttp]. Handlers run on the config's workers
 * ([com.ditchoom.transport.TransportConfig.withWorkers]), and one write of theirs waits as long as the config's write policy says.
 *
 * Whether a client takes what is sent is read from the system's own count on Linux, Android and the JVM. On Apple, on Node and on the JVM of Windows it is
 * seen by pieces of up to 64 KiB, so there a client that takes less than about a kilobyte a second needs a longer
 * [com.ditchoom.http.server.ServerWaits.write].
 */
@ExperimentalHttpApi
public sealed interface HttpTcpServerOptions {
    public val shared: HttpServerOptions

    /** What the server has for HTTP/1.1 alone. */
    public val http1: H1ServerSettings

    /** What the server has for HTTP/2 alone. */
    public val http2: H2ServerSettings

    /**
     * Where a connection is pumped, and where its lane runs; never a main dispatcher. The default, on the JVM and Android, is the library's pump threads, one
     * per connection for life; elsewhere `Dispatchers.Default`, one task at a time.
     */
    public val dispatcher: CoroutineDispatcher

    /** These options for [bindHttp], the one server that speaks HTTP/1.1. */
    public fun withHttp1(settings: H1ServerSettings): HttpTcpServerOptions = BothVersions(shared, settings, http2, dispatcher)

    public fun withHttp2(settings: H2ServerSettings): HttpTcpServerOptions

    /** These options with [dispatcher]. A thread of your own is closed after the server: what waits on a closed one may never go on. */
    public fun withDispatcher(dispatcher: CoroutineDispatcher): HttpTcpServerOptions
}

/**
 * What an HTTP server on TCP is told that says nothing of HTTP/1.1: for [com.ditchoom.http.h2.server.bindHttp2], and as good for [bindHttp]. Made from
 * [HttpServerOptions] by [withHttp2] or [withDispatcher]. Its [withHttp1] answers what [com.ditchoom.http.h2.server.bindHttp2] does not take.
 */
@ExperimentalHttpApi
public class Http2ServerOptions internal constructor(
    override val shared: HttpServerOptions,
    override val http2: H2ServerSettings,
    override val dispatcher: CoroutineDispatcher,
) : HttpTcpServerOptions {
    /** [H1ServerSettings.Default]. */
    override val http1: H1ServerSettings get() = H1ServerSettings.Default

    override fun withHttp2(settings: H2ServerSettings): Http2ServerOptions = Http2ServerOptions(shared, settings, dispatcher)

    override fun withDispatcher(dispatcher: CoroutineDispatcher): Http2ServerOptions = Http2ServerOptions(shared, http2, dispatcher)

    override fun toString(): String = "Http2ServerOptions($shared, $http2)"
}

@ExperimentalHttpApi
internal class BothVersions(
    override val shared: HttpServerOptions,
    override val http1: H1ServerSettings,
    override val http2: H2ServerSettings,
    override val dispatcher: CoroutineDispatcher,
) : HttpTcpServerOptions {
    override fun withHttp2(settings: H2ServerSettings): HttpTcpServerOptions = BothVersions(shared, http1, settings, dispatcher)

    override fun withDispatcher(dispatcher: CoroutineDispatcher): HttpTcpServerOptions = BothVersions(shared, http1, http2, dispatcher)

    override fun toString(): String = "HttpTcpServerOptions($shared, $http1, $http2)"
}

/** These options for [bindHttp], with what the server has for HTTP/1.1 alone. */
@ExperimentalHttpApi
public fun HttpServerOptions.withHttp1(settings: H1ServerSettings): HttpTcpServerOptions = onTcp().withHttp1(settings)

/** These options for [bindHttp] and [com.ditchoom.http.h2.server.bindHttp2], which both take the result, with what the server has for HTTP/2 alone. */
@ExperimentalHttpApi
public fun HttpServerOptions.withHttp2(settings: H2ServerSettings): Http2ServerOptions = onTcp().withHttp2(settings)

/**
 * These options for [bindHttp] and [com.ditchoom.http.h2.server.bindHttp2], which both take the result, pumping connections on [dispatcher], never a main one. A
 * thread of your own is closed after the server: what waits on a closed one may never go on.
 */
@ExperimentalHttpApi
public fun HttpServerOptions.withDispatcher(dispatcher: CoroutineDispatcher): Http2ServerOptions = onTcp().withDispatcher(dispatcher)

/** What a server on TCP does when it is told no more than these. */
internal fun HttpServerOptions.onTcp(): Http2ServerOptions = Http2ServerOptions(this, H2ServerSettings.Default, defaultPump())
