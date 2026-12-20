@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.checkField
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Step
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Marks what only generated code calls: the staged exchange a generated method drives. An application calls the
 * generated `XApi(http, …)` entry function instead.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR)
public annotation class HttpBindingApi

/**
 * The HTTP client of one origin, named after its protocol: the target a generated `XApi(http, …)` runs on. Every call
 * through it shares its pooled HTTP/1.1 connections ([PoolLimits]), dialled on [Transport.run]; DNS, Happy Eyeballs and
 * TLS are the transport's.
 *
 * ```
 * connectionScope {
 *     val http = http(TcpConnection.transport(Dial("users.example.com", 443), TransportConfig.Default, tls = TlsConfig.Default), Origin.Https("users.example.com"))
 *     val api = UserApi(http.intercept(retry(RetryPolicy.Default, http.clock)), json = Json)
 * }
 * ```
 *
 * A call succeeds only with its response whole: every byte of its `Content-Length`, or its last chunk. The exception is a
 * response with neither (HTTP/1.0, or `Connection: close` with no length), which ends when the server closes: cut short
 * by that close over plain TCP, it looks whole, and the call succeeds with what came. Over TLS on the JVM, Android and
 * Linux it succeeds only when the server ended it with `close_notify`, and fails [End.Lost] (`EndUnconfirmed`) otherwise; on Apple and Node,
 * whose TLS does not tell, it looks whole there too. Check such content yourself.
 *
 * A value: [intercept] and [step] answer a new [Http] on the same connections. Main-thread safe: nothing blocks, and the
 * connections are pumped on [HttpSettings.dispatcher]. It belongs to the [ConnectionScope] that made it ([http]): the owner's end,
 * or [shutdown], ends every connection. A call after it fails [End.WeClosed] (the owner's [ScopeEnded] once the owner ended), and
 * an error body not yet read is released.
 */
@ExperimentalHttpApi
public class Http internal constructor(
    internal val core: HttpCore,
    private val layers: List<Interceptor>,
    internal val steps: Array<Step<FieldsWriter>>,
) {
    internal val interceptors: Interceptors =
        if (layers.isEmpty()) {
            Interceptors.None
        } else {
            Interceptors.of(
                layers[0],
                *layers.drop(1).toTypedArray(),
            )
        }
    private val spare = AtomicReference(emptyArray<Exchange>())

    /** Where every buffer of this client comes from: what an error body's [body] decodes into. */
    public val buffers: BufferFactory get() = core.buffers

    /** The transport's clock, the one `retry` should wait on. */
    public val clock: com.ditchoom.sansio.Clock get() = core.pool.clock

    /** This client with [interceptor] outside every interceptor it has: `http.intercept(a).intercept(b)` runs `b` first. */
    public fun intercept(interceptor: Interceptor): Http = Http(core, listOf(interceptor) + layers, steps)

    /** This client with [step] editing every request's fields after the method's own, with no coroutine and no allocation. */
    public fun step(step: Step<FieldsWriter>): Http = Http(core, layers, steps + step)

    /**
     * Ends this origin's connections on their own, for every [Http] made from it, and leaves the owner that holds them. [Shutdown.Graceful]
     * refuses new calls (they fail as a call on a closed client does), lets the calls under way finish, and closes each connection as it
     * goes idle, within its limit; what is left at the limit ends as with [Shutdown.Immediate], which cuts every link now. The answer is
     * [ShutdownReport.Clean], or an [HttpUnfinished] naming each request the end cut before its response came: [RequestUnfinished.NotSent]
     * is safe to send again, [RequestUnfinished.SentNoAck] may have been acted on. An error body not yet read is released. Safe to call twice.
     */
    public suspend fun shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = core.owned.closeAlone(how)

    /** Begins a call of [route]: a pooled exchange the generated method fills, then [Exchange.receive]s. */
    @HttpBindingApi
    public fun begin(route: Route): Exchange {
        val ex = takeSpare()
        ex.begin(route, core.ids.incrementAndFetch())
        return ex
    }

    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
    private fun takeSpare(): Exchange {
        val pool = spare.load()
        for (ex in pool) if (ex.claim()) return ex
        val made = Exchange(this)
        val _ = made.claim()
        // Kept for the next call when the array did not change meanwhile; otherwise this one is used once.
        if (pool.size < MAX_SPARE) {
            val _ = spare.compareAndSet(pool, pool + made)
        }
        return made
    }

    override fun toString(): String = "Http(${core.authority}, ${layers.size} interceptors)"

    private companion object {
        const val MAX_SPARE = 64
    }
}

/** What every [Http] made from one origin shares. */
internal class HttpCore(
    transport: Transport,
    val authority: Authority,
    val buffers: BufferFactory,
    chosen: HttpSettings,
    owner: ConnectionScope,
    pause: (Int) -> Unit,
) {
    /** The settings of the client: the app's, and where its connections run unless it chose, the transport's say (a test's network steps its own). */
    val settings: HttpSettings = chosen.pumpedOn(transport)
    val scope = CoroutineScope(SupervisorJob() + settings.dispatcher)
    val pool = Pool(transport, settings, scope, owner, pause)
    val ids = AtomicLong(0)

    /** What error bodies are kept in: the client's, not a connection's, so a body outlives the connection it closed. */
    val evidence = EvidenceBudget(settings.evidence)

    /** How the owner ends this origin's connections. */
    val owned = OwnedHttp(this, LinkNames.next("http"), owner.onThrow)
}

/**
 * The HTTP client of the origin [origin], reached through [transport], owned by this [ConnectionScope]: its pooled connections end
 * with the owner (or with [Http.shutdown]), and an owner that already ended makes a client whose every call fails. Every buffer it makes
 * (request fields, a response assembled from pieces, a copied body, an encoded one) comes from [buffers]: the transport's own memory
 * unless a caller names other.
 */
@ExperimentalHttpApi
public fun ConnectionScope.http(
    transport: Transport,
    origin: Origin,
    buffers: BufferFactory = transport.memory,
    settings: HttpSettings = HttpSettings.Default,
): Http = httpOn(this, transport, origin.authority, buffers, settings, Pool.NoPause)

/** As [http], with a hook at the pool's race points (tests). */
internal fun httpOn(
    owner: ConnectionScope,
    transport: Transport,
    authority: Authority,
    buffers: BufferFactory,
    settings: HttpSettings,
    pause: (Int) -> Unit,
): Http {
    val core = HttpCore(transport, authority, buffers, settings, owner, pause)
    core.owned.takenOnto(owner)
    return Http(core, emptyList(), emptyArray())
}

/**
 * One method of an API as generated code declares it, built once: its [method], whether it is replay-safe, and the
 * fields every request of it carries.
 */
@ExperimentalHttpApi
@HttpBindingApi
public class Route private constructor(
    public val method: Method,
    public val replay: ReplaySafety,
    internal val names: Array<FieldName>,
    internal val values: Array<String>,
) {
    public constructor(method: Method, replay: ReplaySafety) : this(method, replay, emptyArray(), emptyArray())

    /**
     * This route with the field [name]: [value] on every request.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [name] is not a token or [value] not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself.
     */
    public fun withField(
        name: FieldName,
        value: String,
    ): Route {
        checkNotReserved(name)
        checkField(name, value)
        val safe = if (isIdempotencyKey(name)) ReplaySafety.Safe else replay
        return Route(method, safe, names + name, values + value)
    }

    override fun toString(): String = "Route($method, $replay, fields=${names.size})"
}

/** A field the connection writes itself (Host, Content-Length, Transfer-Encoding, Connection) was given to a request. */
@ExperimentalHttpApi
public class FieldReserved(
    public val name: FieldName,
) : IllegalArgumentException() {
    override fun toString(): String = "FieldReserved(${name.text})"
}

private val reserved =
    arrayOf(FieldNames.Host, FieldNames.ContentLength, FieldNames.TransferEncoding, FieldNames.Connection, FieldNames.KeepAlive)

internal fun checkNotReserved(name: FieldName) {
    for (r in reserved) if (r.text.equals(name.text, ignoreCase = true)) throw FieldReserved(name)
}

/** Whether [name] is `Idempotency-Key`, which makes a call replay-safe. */
internal fun isIdempotencyKey(name: FieldName): Boolean = name.text.equals("idempotency-key", ignoreCase = true)
