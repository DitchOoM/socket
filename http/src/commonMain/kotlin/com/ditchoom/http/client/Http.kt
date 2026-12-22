@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpClients
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RedirectFieldsWithheld
import com.ditchoom.http.Redirects
import com.ditchoom.http.RequestResent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.checkField
import com.ditchoom.http.h2.pipe.PipeMemory
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.Level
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
import kotlin.time.Duration

/**
 * Marks what only generated code calls: the staged exchange a generated method drives. An application calls the
 * generated `XApi(http, …)` entry function instead.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR)
public annotation class HttpBindingApi

/**
 * One origin of an [HttpClient], with its own interceptors and steps (its credentials): the target a generated `XApi(http, …)` runs on.
 * Made with [HttpClient.at]; it owns nothing, its calls run on the client's connections and end with the client.
 *
 * ```
 * val users = client.at(Origin.Https("users.example.com")).step { head, _ -> head.add(FieldNames.Authorization, "Bearer $token") }
 * val api = UserApi(users.intercept(retry(RetryPolicy.Default, users.clock)), json = Json)
 * ```
 *
 * A field a [step] adds goes to this origin only: a redirect to another origin drops the credentials.
 *
 * A call succeeds only with its response whole: every byte of its `Content-Length`, or its last chunk. The exception is a
 * response with neither (HTTP/1.0, or `Connection: close` with no length), which ends when the server closes: cut short
 * by that close over plain TCP, it looks whole, and the call succeeds with what came. Over TLS on the JVM, Android and
 * Linux it succeeds only when the server ended it with `close_notify`, and fails [End.Lost] (`EndUnconfirmed`) otherwise; on Apple and Node,
 * whose TLS does not tell, it looks whole there too. Check such content yourself.
 *
 * A value: [intercept] and [step] answer a new [Http] on the same connections. Main-thread safe: nothing blocks, and the
 * connections are pumped on [HttpSettings.dispatcher]. A call after the client's end fails [End.WeClosed] (the owner's [ScopeEnded] once the owner ended), and
 * an error body not yet read is released.
 */
@ExperimentalHttpApi
public class Http internal constructor(
    @PublishedApi internal val caller: Caller,
    /** Where its calls go. */
    public val origin: Origin,
) {
    internal val core: HttpCore get() = caller.core

    /** Where every buffer of this client comes from: what an error body's [body] decodes into. */
    public val buffers: BufferFactory get() = core.buffers

    /** The transport's clock, the one `retry` should wait on. */
    public val clock: com.ditchoom.sansio.Clock get() = core.dials.clock

    /** This client with [interceptor] outside every interceptor it has: `http.intercept(a).intercept(b)` runs `b` first. */
    public fun intercept(interceptor: Interceptor): Http = Http(caller.within(interceptor), origin)

    /** This client with [step] editing every request's fields after the method's own, with no coroutine and no allocation. */
    public fun step(step: Step<FieldsWriter>): Http = Http(caller.after(step), origin)

    /**
     * Ends the client's connections on their own, for every [Http] made from it, and leaves the owner that holds them. [Shutdown.Graceful]
     * refuses new calls (they fail as a call on a closed client does), lets the calls under way finish, and closes each connection as it
     * goes idle, within its limit; what is left at the limit ends as with [Shutdown.Immediate], which cuts every link now. The answer is
     * [ShutdownReport.Clean], or an [HttpUnfinished] naming each request the end cut before its response came: [RequestUnfinished.NotSent]
     * is safe to send again, [RequestUnfinished.SentNoAck] may have been acted on. An error body not yet read is released. Safe to call twice.
     */
    public suspend fun shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = core.owned.closeAlone(how)

    /** Begins a call of [route]: a pooled exchange the generated method fills, then [Exchange.receive]s. */
    @HttpBindingApi
    public fun begin(route: Route): Exchange = caller.begin(route, origin)

    override fun toString(): String = "Http($origin, ${caller.layers.size} interceptors)"
}

/** Who makes calls on a client: its interceptors and steps, and the exchanges its calls use again. */
@PublishedApi
internal class Caller(
    val core: HttpCore,
    val layers: List<Interceptor>,
    val steps: Array<Step<FieldsWriter>>,
) {
    val interceptors: Interceptors =
        if (layers.isEmpty()) Interceptors.None else Interceptors.of(layers[0], *layers.drop(1).toTypedArray())

    /** This caller with [interceptor] outside its own. */
    fun within(interceptor: Interceptor): Caller = Caller(core, listOf(interceptor) + layers, steps)

    /** This caller with [step] after its own. */
    fun after(step: Step<FieldsWriter>): Caller = Caller(core, layers, steps + step)

    /** Begins a call of [route] to [to]. */
    fun begin(
        route: Route,
        to: Origin,
    ): Exchange {
        val ex = core.exchanges.take(this)
        ex.begin(this, route, core.ids.incrementAndFetch(), to)
        return ex
    }
}

/** The exchanges a client's calls use again, with the memory each holds between them, until the client's end. */
internal class Exchanges(
    private val state: PoolState,
) {
    private val spare = AtomicReference(emptyArray<Exchange>())

    /** One for a call of [caller]: whoever begins it owns it until [giveBack]. */
    fun take(caller: Caller): Exchange {
        val pool = spare.load()
        for (ex in pool) if (ex.claim()) return ex
        val made = Exchange(caller)
        made.claim().let { }
        // Kept for the next call when the array did not change meanwhile; otherwise this one is used once.
        if (pool.size < MAX_SPARE) spare.compareAndSet(pool, pool + made).let { }
        return made
    }

    /** The call [ex] was taken for is over. */
    fun giveBack(ex: Exchange) {
        if (spare.load().none { it === ex }) return ex.dispose()
        ex.free()
        // The client ended meanwhile and may have looked before this.
        if (state.isClosed) release()
    }

    /** The call [ex] was taken for left an attempt: its connection may still read it, so no other call has it again. */
    fun drop(ex: Exchange) {
        while (true) {
            val pool = spare.load()
            if (pool.none { it === ex }) return
            if (spare.compareAndSet(pool, pool.filter { it !== ex }.toTypedArray())) return
        }
    }

    /** How many are kept (tests). */
    val size: Int get() = spare.load().size

    /** The client is over: what no call has goes back now, and the rest as its call ends. */
    fun release() {
        for (ex in spare.load()) if (ex.claim()) ex.dispose()
    }

    private companion object {
        const val MAX_SPARE = 64
    }
}

/** Which calls of a client may be sent again under a server that perhaps read them: [HttpSettings.resend], or for a transport of the caller's own any replay-safe one. */
internal sealed interface Resending {
    class As(
        val chosen: Resend,
    ) : Resending

    /** GET, HEAD and OPTIONS without content, and every other call its route says is replay-safe (a `PUT`, a `POST` with an idempotency key). */
    object ReplaySafe : Resending
}

/** What everything made from one client shares: its settings, its connections to every origin, and its place with its owner. */
internal class HttpCore(
    val dials: Dials,
    val buffers: BufferFactory,
    chosen: HttpSettings,
    owner: ConnectionScope,
    pause: (Int) -> Unit,
    val resend: Resending,
) {
    /** The settings of the client: the app's, and where its connections run unless it chose, the network's say (a test's steps its own). */
    val settings: HttpSettings = chosen.pumpedOn(dials)
    val scope = CoroutineScope(SupervisorJob() + settings.dispatcher)
    val state = PoolState(owner, pause)
    val sites = Sites(Makings(dials, settings, state, scope))
    val stages: List<HopStage> = settings.stages
    val ids = AtomicLong(0)
    val exchanges = Exchanges(state)

    /** Where contents join their pieces and written ones are built: one small pool for the client, not one for each call. */
    val pipes = PipeMemory(buffers)

    /** What error bodies are kept in: the client's, not a connection's, so a body outlives the connection it closed. */
    val evidence = EvidenceBudget(settings.evidence)

    /** How the owner ends this client's connections. */
    val owned = OwnedHttp(this, LinkNames.next("http"), owner.onThrow)
    private val watch: HttpWatch = HttpWatch.of(dials.watch(), owned.at)

    /** The client sends a request again by itself: the connection that had it ended with [end]. */
    fun resent(
        method: Method,
        end: End,
    ) = watch.tell(HttpClients, Level.Info) { client -> RequestResent(client, method, end) }

    /** A redirect to [to] left the request's fields [names] behind. */
    fun withheld(
        to: Origin,
        names: List<FieldName>,
    ) = watch.tell(HttpClients, Level.Info) { client -> RedirectFieldsWithheld(client, to, names) }

    fun stopLending(
        within: Duration = Duration.ZERO,
        by: CloseAsker = CloseAsker.App,
    ) {
        state.close()
        for (site in sites.all()) site.stopLending(within, by)
    }

    fun cutAll() {
        state.close()
        for (site in sites.all()) site.cutAll()
    }

    suspend fun awaitPumps() {
        for (site in sites.all()) site.awaitPumps()
    }

    fun owing(): Owing = state.owing(sites.all().map { it.own.owing() })
}

/**
 * The HTTP client of the one origin [origin], reached through [transport], owned by this [ConnectionScope]: for a test, or a link the
 * application made itself. HTTP/1.1; redirects are the caller's. An application reaches origins with [httpClient].
 * Every buffer it makes (request fields, a response assembled from pieces, a copied body, an encoded one) comes from [buffers]: the
 * transport's own memory unless a caller names other.
 */
@ExperimentalHttpApi
@InternalHttpApi
public fun ConnectionScope.http(
    transport: Transport,
    origin: Origin,
    buffers: BufferFactory = transport.memory,
    settings: HttpSettings = HttpSettings.Default,
): Http = httpOn(this, transport, origin, buffers, settings, Pool.NoPause)

/** As [http], with a hook at the pool's race points (tests). */
internal fun httpOn(
    owner: ConnectionScope,
    transport: Transport,
    origin: Origin,
    buffers: BufferFactory,
    settings: HttpSettings,
    pause: (Int) -> Unit,
): Http {
    val core = HttpCore(TransportDials(transport), buffers, settings.withRedirects(Redirects.Off), owner, pause, Resending.ReplaySafe)
    core.owned.takenOnto(owner)
    return Http(Caller(core, emptyList(), emptyArray()), origin)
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
