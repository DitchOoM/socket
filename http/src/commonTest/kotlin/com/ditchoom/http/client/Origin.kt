package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseLost
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One scripted origin: an [HttpOrigin] over a [VirtualTransport] on a [VirtualClock], its connections pumped inline on the
 * test's thread. Each dial waits for [open]; the test plays the server on the link it answers.
 */
internal class Origin(
    maxConnections: Int = 6,
    wait: Deadline = Deadline.UntilClosed,
    maxContentBytes: Long = 8L * 1024 * 1024,
    pause: (Int) -> Unit = Pool.NoPause,
    limits: PoolLimits = PoolLimits.Default,
    startAt: Long = 0,
    settings: (HttpSettings) -> HttpSettings = { it },
    watching: Watch = Watch.Off,
    config: TransportConfig = TransportConfig.Default,
) {
    val clock = VirtualClock().also { it.advance(startAt) }
    val net = VirtualTransport(clock).also { it.watching = watching }
    val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
    val http =
        httpOn(
            owner,
            net,
            com.ditchoom.http.Origin
                .Http("example.test"),
            BufferFactory.managed(),
            settings(
                HttpSettings.Default
                    .withMaxContentBytes(maxContentBytes.bytes)
                    .withDispatcher(Dispatchers.Unconfined)
                    .withPool(
                        limits
                            .withMaxConnections(
                                maxConnections,
                            ).withWait(wait),
                    ),
            ),
            pause,
        )
    val pool: Pool get() = http.pool

    /** Error-body bytes lent out and not yet given back. */
    fun held(): Long = http.core.evidence.let { it.limits.totalBytes - it.remaining() }

    fun open(): MachineHarness = net.open()

    suspend fun get(path: String): Outcome<String, Failure> {
        val ex = http.begin(GET)
        ex.path(path)
        return BuiltRequest(ex).read(Bodies.Text)
    }

    suspend fun post(
        path: String,
        text: String,
        idempotencyKey: String = "",
    ): Outcome<String, Failure> {
        val ex = http.begin(POST)
        ex.path(path)
        if (idempotencyKey.isNotEmpty()) ex.header(com.ditchoom.sansio.FieldName("idempotency-key"), idempotencyKey)
        ex.body(Bodies.PlainText, text)
        return BuiltRequest(ex).read(Bodies.Text)
    }

    companion object {
        val GET = Route(Method.Get, ReplaySafety.Safe)
        val POST = Route(Method.Post, ReplaySafety.Unsafe)

        suspend fun get(
            http: HttpOrigin,
            path: String,
        ): Outcome<String, Failure> {
            val ex = http.begin(GET)
            ex.path(path)
            return BuiltRequest(ex).read(Bodies.Text)
        }

        fun ok(
            body: String,
            vararg fields: String,
        ): String = "HTTP/1.1 200 OK\r\ncontent-length: ${body.length}\r\n" + fields.joinToString("") { "$it\r\n" } + "\r\n" + body
    }
}

/** The HTTP/1.1 connections of this client's origin. */
internal val HttpOrigin.pool: Pool get() = core.sites.at(origin).own

/** Ends the client this is a view of, as [HttpClient.shutdown] does: a test over one origin holds no [HttpClient]. */
internal suspend fun HttpOrigin.shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = core.owned.closeAlone(how)

/** Ends this client's connections now, as an app's immediate shutdown does. */
internal suspend fun HttpOrigin.endNow() {
    shutdown(Shutdown.Immediate).let { }
}

/** [httpOn] on an owner of its own, for a test that holds no owner. */
internal fun httpForTest(
    transport: Transport,
    origin: com.ditchoom.http.Origin,
    buffers: BufferFactory = transport.memory,
    settings: HttpSettings = HttpSettings.Default,
    pause: (Int) -> Unit = Pool.NoPause,
): HttpOrigin = httpOn(ConnectionScope(CoroutineScope(SupervisorJob())), transport, origin, buffers, settings, pause)

internal fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("expected Ok, was $it") })

/** Why it failed; its evidence is released on the way out, as for any caller who keeps the failure and not a copy. */
internal fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("expected a failure, was $it") }, { it })

/** The request line of what [this] link was sent since the last take. */
internal fun MachineHarness.requestLine(): String {
    val text = written()
    assertTrue(text.isNotEmpty(), "nothing was sent on this link")
    return text.substringBefore("\r\n")
}

/** What a call's failure says about the link or the interceptor under it: a [ResponseLost.ConnectionEnded] is its end, an `Intercepted` its reason. */
internal fun Failure.raw(): Failure =
    when (this) {
        is ResponseLost.ConnectionEnded -> end
        is ResponseLost.Intercepted -> why
        is RequestNotSent.Intercepted -> why
        else -> this
    }
