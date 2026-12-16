@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.StreamOpen
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.AdmissionBounds
import com.ditchoom.quic.quiche.core.demux.FutureTokens
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Every way a connection can end, driven through the public connect and bind over real loopback sockets, gives the process's
 * I/O pool back every run it took. The test's own buffers are freed (streams are written with the library's scoped write, a
 * datagram's payload is freed once sent), so a run still out after the connections ended is the library's.
 *
 * Each ending runs `n` connections and then `3n` more; the pool's count of runs out, read when the connections have ended
 * (waited for to a bound, never a fixed time), may not be higher after the `4n` than after the `n`. A leak grows with the
 * connections; a cache the library keeps does not. Each ending runs with and without datagrams sent both ways and never read.
 * `ENDINGS_N` sets `n` for a bigger run.
 */
class EndingsGiveRunsBackTests {
    @Test
    fun everyWayAConnectionEndsGivesItsRunsBack() =
        recordedBlocking(Dispatchers.IO) {
            val only = System.getenv("ENDINGS_ONLY")
            val rows =
                listOf(false, true).flatMap { dg ->
                    endings(Env(dg)).filter { only == null || only.split('|').any { o -> it.name.contains(o) } }.map { measured(it) }
                }
            println("ENDINGS n=$N: ending | out after warm-up | after n | after 4n | after the server stopped")
            rows.forEach { println("ENDINGS ${it.line()}") }
            val grew = rows.filter { it.after4n > it.afterN || it.error != null }
            assertTrue(grew.isEmpty(), "endings that kept more runs after ${4 * N} connections than after $N: ${grew.map { it.line() }}")
        }

    // ---- the measure ----

    private class Row(
        val name: String,
        val warm: Int,
        val afterN: Int,
        val after4n: Int,
        val stopped: Int?,
        val error: String? = null,
    ) {
        fun line() = "$name | $warm | $afterN | $after4n | ${stopped ?: "-"}${error?.let { " | $it" } ?: ""}"
    }

    /** An ending that threw is a row of its own, so one failing ending does not hide the numbers of the rest. */
    private suspend fun measured(ending: Ending): Row =
        try {
            measure(ending)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (System.getenv("ENDINGS_RETHROW") != null) throw e
            Row(ending.name, 0, 0, 0, null, "threw ${e.message?.take(200)}")
        }

    private suspend fun measure(ending: Ending): Row {
        println("ENDINGS start ${ending.name}")
        val before = outNow()
        return when (ending) {
            is Ending.OnServer ->
                ending.env.serving(ending.serverOptions, ending.handler) { listener ->
                    val port = listener.port
                    batches(WARM_UP, ending.width) { ending.round(this, port, it) }
                    val warm = settle(before, WARM_NANOS) - before
                    batches(N, ending.width) { ending.round(this, port, it) }
                    val afterN = settle(before + warm) - before
                    batches(3 * N, ending.width) { ending.round(this, port, N + it) }
                    val after4n = settle(before + warm) - before
                    Row(ending.name, warm, afterN, after4n, null)
                }.let { row ->
                    val stopped = settle(before + row.warm) - before
                    Row(row.name, row.warm, row.afterN, row.after4n, stopped)
                }
            is Ending.Alone -> {
                batches(WARM_UP, ending.width) { ending.round(this, it) }
                val warm = settle(before, WARM_NANOS) - before
                batches(N, ending.width) { ending.round(this, it) }
                val afterN = settle(before + warm) - before
                batches(3 * N, ending.width) { ending.round(this, N + it) }
                val after4n = settle(before + warm) - before
                Row(ending.name, warm, afterN, after4n, null)
            }
        }
    }

    private suspend fun batches(
        count: Int,
        width: Int,
        round: suspend CoroutineScope.(Int) -> Unit,
    ) {
        for (from in 0 until count step width) {
            coroutineScope {
                (from until minOf(count, from + width))
                    .map { i -> async { withTimeout(ROUND_BOUND) { coroutineScope { round(i) } } } }
                    .awaitAll()
            }
        }
    }

    /** The runs out, less the idle read bank the process keeps on purpose. */
    private fun outNow(): Int {
        IdleReadBank.process.drain()
        return PoolRuns.out()
    }

    /** Waits, to a wide bound, until no more than [target] runs are out; answers what is out then. */
    private suspend fun settle(
        target: Int,
        within: Long = SETTLE_NANOS,
    ): Int {
        var now = outNow()
        val bound = System.nanoTime() + within
        while (now > target && System.nanoTime() < bound) {
            delay(10.milliseconds)
            now = outNow()
        }
        return now
    }

    // ---- the environment ----

    private class Boom : RuntimeException("boom")

    private class Env(
        val datagrams: Boolean,
    ) {
        fun options(
            idle: Duration = 30.seconds,
            tweak: (QuicOptions) -> QuicOptions = { it },
        ): QuicOptions =
            tweak(
                coreTestOptions.copy(
                    idleTimeout = IdleTimeout.After(idle),
                    datagrams = if (datagrams) DatagramSupport.Enabled(DatagramOptions()) else DatagramSupport.Disabled,
                ),
            )

        suspend fun <R> serving(
            options: QuicOptions,
            handler: suspend QuicConnection.() -> Unit,
            host: String = LOOPBACK,
            port: Int = 0,
            tls: QuicTlsConfig = platformTlsConfig(),
            block: suspend (QuicListener) -> R,
        ): R =
            QuicListener
                .bind(Quiche, port, ALPN, tls, options, host) {
                    val listener = this
                    coroutineScope {
                        val serving = launch { serve(handler) }
                        try {
                            block(listener)
                        } finally {
                            listener.close()
                            serving.join()
                        }
                    }
                }.orReturn { fail("not bound: $it") }

        suspend fun dial(
            port: Int,
            options: QuicOptions = options(),
        ): QuicConnection = QuicConnection.connect(Quiche, LOOPBACK, port, ALPN, options).orReturn { fail("not connected: $it") }

        /** Sends [DATAGRAMS] datagrams that nobody reads, when the ending runs with datagrams. */
        suspend fun unread(connection: QuicConnection) {
            if (!datagrams) return
            repeat(DATAGRAMS) {
                val payload = connection.bufferFactory.allocate(64.bytes)
                repeat(64) { payload.writeByte(it.toByte()) }
                payload.resetForRead()
                connection.datagrams.send(payload).let { }
                payload.freeIfNeeded()
            }
        }

        val echo: suspend QuicConnection.() -> Unit = {
            unread(this)
            handleStreams {
                val s = this
                if (s is QuicStream) {
                    s.receive.markReplaySafe()
                    s.readEach { s.write(this).let { } }
                }
            }.let { }
        }

        val leaves: suspend QuicConnection.() -> Unit = { unread(this) }

        val throws: suspend QuicConnection.() -> Unit = {
            unread(this)
            throw Boom()
        }

        /** Takes no stream and reads nothing: the peer's writes wait on flow control. */
        val holds: suspend QuicConnection.() -> Unit = {
            unread(this)
            awaitEnd().let { }
        }
    }

    private suspend fun QuicStream.say(count: Int) {
        write { repeat(count) { writeByte(1) } }.orReturn { fail("write: $it") }
    }

    /** A write to a peer that may have ended already: how it went is not the question. */
    private suspend fun QuicStream.sayAnyway(count: Int) {
        write { repeat(count) { writeByte(1) } }.let { }
    }

    private suspend fun QuicStream.hear(count: Int) {
        var got = 0
        while (got < count) {
            got += read { remaining.also { skip() } }.orReturn { return }
        }
    }

    /** A connection the peer or the idle timeout ended is still the caller's to close, which gives back what it still holds. */
    private suspend fun QuicConnection.endsAndCloses() {
        withTimeout(WAIT) { awaitEnd() }
        close().let { }
    }

    private suspend fun <S> StreamOpen<S>.opened(): S = getOrElse { fail("no stream: $it") }

    private suspend fun QuicConnection.echoOnce() {
        val s = openStream().opened()
        s.say(PAYLOAD)
        s.hear(PAYLOAD)
        s.finish().let { }
    }

    // ---- the endings ----

    private sealed class Ending(
        val name: String,
        val width: Int,
    ) {
        /** Rounds against one listener that serves with [handler] under [serverOptions] for the whole ending. */
        class OnServer(
            name: String,
            val env: Env,
            val serverOptions: QuicOptions,
            val handler: suspend QuicConnection.() -> Unit,
            width: Int = WIDTH,
            val round: suspend CoroutineScope.(port: Int, i: Int) -> Unit,
        ) : Ending(name + if (env.datagrams) " +dg" else "", width)

        /** Rounds that bind and stop their own servers. */
        class Alone(
            name: String,
            env: Env,
            width: Int = WIDTH / 2,
            val round: suspend CoroutineScope.(i: Int) -> Unit,
        ) : Ending(name + if (env.datagrams) " +dg" else "", width)
    }

    private fun endings(env: Env): List<Ending> {
        val serverOptions = env.options()
        val shortIdle = env.options(idle = 1.seconds)

        fun onServer(
            name: String,
            handler: suspend QuicConnection.() -> Unit = env.echo,
            options: QuicOptions = serverOptions,
            round: suspend CoroutineScope.(Int, Int) -> Unit,
        ) = Ending.OnServer(name, env, options, handler, round = round)

        return listOf(
            onServer("close by client, graceful") { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.echoOnce()
                c.close(QuicCloseChoice.Graceful())
            },
            onServer("close by client, immediate") { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.echoOnce()
                c.close(QuicCloseChoice.Immediate())
            },
            onServer(
                "close by server",
                handler = {
                    env.unread(this)
                    val connection = this
                    handleStreams {
                        val s = this
                        if (s is QuicStream) {
                            s.read { s.write(this).let { } }.let { }
                            connection.close().let { }
                        }
                    }.let { }
                },
            ) { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.echoOnce()
                c.close()
            },
            onServer(
                "handler returns with bytes unread",
                handler = env.leaves,
            ) { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.openStream { sayAnyway(PAYLOAD) }.let { }
                c.endsAndCloses()
            },
            onServer("handler throws", handler = env.throws) { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.openStream { sayAnyway(PAYLOAD) }.let { }
                c.endsAndCloses()
            },
            onServer("caller cancelled while connecting") { port, i ->
                val job = launch { QuicConnection.connect(Quiche, LOOPBACK, port, ALPN, env.options()) { awaitCancellation() } }
                delay((i % 4).milliseconds)
                job.cancelAndJoin()
            },
            onServer("caller cancelled while reading", handler = env.holds) { port, _ ->
                val inside = CompletableDeferred<Unit>()
                val job =
                    launch {
                        QuicConnection.connect(Quiche, LOOPBACK, port, ALPN, env.options()) {
                            env.unread(this)
                            openStream {
                                inside.complete(Unit)
                                hear(1)
                            }.let { }
                        }
                    }
                inside.await()
                job.cancelAndJoin()
            },
            onServer("caller cancelled while writing", handler = env.holds) { port, _ ->
                val inside = CompletableDeferred<Unit>()
                val job =
                    launch {
                        QuicConnection.connect(Quiche, LOOPBACK, port, ALPN, env.options()) {
                            env.unread(this)
                            openStream {
                                inside.complete(Unit)
                                while (true) sayAnyway(WRITE_CHUNK)
                            }.let { }
                        }
                    }
                inside.await()
                delay(20.milliseconds)
                job.cancelAndJoin()
            },
            Ending.OnServer(
                "caller cancelled while opening",
                env,
                env.options { it.copy(incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(1u))) },
                env.holds,
            ) { port, _ ->
                val held = CompletableDeferred<Unit>()
                val job =
                    launch {
                        QuicConnection.connect(Quiche, LOOPBACK, port, ALPN, env.options()) {
                            env.unread(this)
                            val first = openStream().opened()
                            first.sayAnyway(1)
                            held.complete(Unit)
                            openStream().opened()
                        }
                    }
                held.await()
                delay(20.milliseconds)
                job.cancelAndJoin()
            },
            onServer("connect refused (nobody listening)") { _, _ ->
                val gone = DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0))
                val port = (gone.localAddress as InetSocketAddress).port
                gone.close()
                QuicConnection
                    .connect(
                        Quiche,
                        LOOPBACK,
                        port,
                        ALPN,
                        env.options { it.copy(handshakePolicy = HandshakePolicy.Bounded(300.milliseconds)) },
                    ).fold({ fail("connected to nobody") }, { })
            },
            onServer("certificate check fails") { port, _ ->
                QuicConnection
                    .connect(Quiche, LOOPBACK, port, ALPN, env.options { it.copy(peerVerification = PeerVerification.Required) })
                    .fold({ fail("connected past a failing check") }, { })
            },
            onServer("no common protocol") { port, _ ->
                QuicConnection
                    .connect(Quiche, LOOPBACK, port, Alpn("other"), env.options())
                    .fold({ fail("connected with no common protocol") }, { })
            },
            Ending.OnServer("peer goes silent, idle timeout ends it", env, shortIdle, env.echo) { port, _ ->
                UdpProxy(port).use { proxy ->
                    val c = env.dial(proxy.port, shortIdle)
                    env.unread(c)
                    c.echoOnce()
                    proxy.silence()
                    c.endsAndCloses()
                }
            },
            Ending.OnServer("peer's socket closes, idle timeout ends it", env, shortIdle, env.echo) { port, _ ->
                val proxy = UdpProxy(port)
                val c = env.dial(proxy.port, shortIdle)
                env.unread(c)
                c.echoOnce()
                proxy.close()
                c.endsAndCloses()
            },
            Ending.Alone("server stopped with connections open", env) { _ ->
                env.serving(serverOptions, env.echo) { listener ->
                    val cs = List(3) { env.dial(listener.port).also { c -> env.unread(c); c.echoOnce() } }
                    listener.close()
                    cs.forEach { it.endsAndCloses() }
                }
            },
            Ending.Alone("server stopped while connections linger", env) { _ ->
                val released = CompletableDeferred<Unit>()
                val lingering = env.options(idle = 1.seconds) { it.copy(closeLinger = QuicCloseLinger.UntilPeerDone(60.seconds)) }
                env.serving(lingering, { env.unread(this); released.await() }) { listener ->
                    UdpProxy(listener.port).use { proxy ->
                        val c = env.dial(proxy.port, shortIdle)
                        env.unread(c)
                        proxy.silence()
                        released.complete(Unit)
                        listener.close()
                        c.endsAndCloses()
                    }
                }
            },
            Ending.Alone("client and server close at the same moment, graceful", env) { _ -> bothClose(env, QuicCloseChoice.Graceful()) },
            Ending.Alone("client and server close at the same moment, immediate", env) { _ -> bothClose(env, QuicCloseChoice.Immediate()) },
            Ending.Alone("stream: client resets, server stops after", env) { _ -> streamEnds(env, StreamFirst.ClientResets) },
            Ending.Alone("stream: server stops, client resets after", env) { _ -> streamEnds(env, StreamFirst.ServerStops) },
            Ending.Alone("stream: server resets, client stops after", env) { _ -> streamEnds(env, StreamFirst.ServerResets) },
            Ending.Alone("stream: client stops, server resets after", env) { _ -> streamEnds(env, StreamFirst.ClientStops) },
            Ending.Alone("0-RTT accepted", env) { _ -> zeroRtt(env, ServerEarlyData.Accepted) },
            Ending.Alone("0-RTT rejected", env) { _ -> zeroRtt(env, ServerEarlyData.Refused) },
            onServer("bulk transfer cut off in the middle", options = shortIdle) { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                val s = c.openStream().opened()
                val heard = CompletableDeferred<Unit>()
                val reader = launch { s.hear(Int.MAX_VALUE) }
                val writer =
                    launch {
                        repeat(BULK_CHUNKS) {
                            s.sayAnyway(WRITE_CHUNK)
                            if (it == 2) heard.complete(Unit)
                        }
                    }
                heard.await()
                c.close(QuicCloseChoice.Immediate())
                writer.cancelAndJoin()
                reader.cancelAndJoin()
            },
            onServer("bulk transfer cut off, server idle 30 s") { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                val s = c.openStream().opened()
                val heard = CompletableDeferred<Unit>()
                val reader = launch { s.hear(Int.MAX_VALUE) }
                val writer =
                    launch {
                        repeat(BULK_CHUNKS) {
                            s.sayAnyway(WRITE_CHUNK)
                            if (it == 2) heard.complete(Unit)
                        }
                    }
                heard.await()
                c.close(QuicCloseChoice.Immediate())
                writer.cancelAndJoin()
                reader.cancelAndJoin()
            },
            Ending.Alone("retry and a new token", env) { _ -> retried(env, AddressValidation.Retry(), FutureTokens.Issued()) },
            Ending.Alone("retry only", env) { _ -> retried(env, AddressValidation.Retry(), FutureTokens.NotIssued) },
            Ending.Alone("new token only", env) { _ -> retried(env, AddressValidation.Off, FutureTokens.Issued()) },
            Ending.Alone("retry only, datagrams on the server alone", env) { _ ->
                retried(env, AddressValidation.Retry(), FutureTokens.NotIssued, serverDatagrams = true, clientDatagrams = false)
            },
            Ending.Alone("retry only, datagrams on the client alone", env) { _ ->
                retried(env, AddressValidation.Retry(), FutureTokens.NotIssued, serverDatagrams = false, clientDatagrams = true)
            },
            Ending.Alone("a server that lost its state answers with a stateless reset", env) { _ ->
                val first = CompletableDeferred<Int>()
                var serverPort = 0
                val gone = CompletableDeferred<Unit>()
                val c =
                    coroutineScope {
                        val restarted =
                            launch {
                                env.serving(env.options(), env.echo) { listener ->
                                    first.complete(listener.port)
                                    gone.await()
                                }
                            }
                        serverPort = first.await()
                        val c = env.dial(serverPort, env.options(idle = 5.seconds))
                        env.unread(c)
                        c.echoOnce()
                        gone.complete(Unit)
                        restarted.join()
                        c
                    }
                env.serving(env.options(), env.echo, port = serverPort) { _ ->
                    c.openStream { sayAnyway(PAYLOAD) }.let { }
                    c.endsAndCloses()
                }
            },
            Ending.Alone("server over its admission limit", env, width = 1) { _ ->
                withCoreServer(
                    config = ServerConfig(admission = AdmissionBounds(perPass = 1, inProgress = 1)),
                    options = env.options(),
                    onConnection = { core -> core.public().handleStreams { if (this is QuicStream) readEach { write(this).let { } } } },
                ) { server ->
                    coroutineScope {
                        List(ADMISSION_CLIENTS) {
                            async {
                                QuicConnection
                                    .connect(
                                        Quiche,
                                        LOOPBACK,
                                        server.port,
                                        ALPN,
                                        env.options { o -> o.copy(handshakePolicy = HandshakePolicy.Bounded(2.seconds)) },
                                    ).fold({ c -> c.echoOnce(); c.close() }, { })
                            }
                        }.awaitAll()
                    }
                }
            },
        )
    }

    private suspend fun retried(
        env: Env,
        validation: AddressValidation,
        tokens: FutureTokens,
        serverDatagrams: Boolean = env.datagrams,
        clientDatagrams: Boolean = env.datagrams,
    ) {
        val dg = DatagramSupport.Enabled(DatagramOptions())
        withCoreServer(
            config = ServerConfig(addressValidation = validation, futureTokens = tokens),
            options = env.options { it.copy(datagrams = if (serverDatagrams) dg else DatagramSupport.Disabled) },
            onConnection = { core -> core.public().handleStreams { if (this is QuicStream) readEach { write(this).let { } } } },
        ) { server ->
            repeat(2) {
                val c = env.dial(server.port, env.options { it.copy(datagrams = if (clientDatagrams) dg else DatagramSupport.Disabled) })
                c.echoOnce()
                c.close()
            }
        }
    }

    private suspend fun bothClose(
        env: Env,
        choice: QuicCloseChoice,
    ) {
        val serverReady = CompletableDeferred<Unit>()
        val clientReady = CompletableDeferred<Unit>()
        env.serving(env.options(), {
            env.unread(this)
            serverReady.complete(Unit)
            clientReady.await()
            close(choice).let { }
        }) { listener ->
            val c = env.dial(listener.port)
            env.unread(c)
            serverReady.await()
            clientReady.complete(Unit)
            c.close(choice).let { }
        }
    }

    private enum class StreamFirst { ClientResets, ServerStops, ServerResets, ClientStops }

    private suspend fun streamEnds(
        env: Env,
        first: StreamFirst,
    ) {
        val code = QuicAppErrorCode(7)
        val clientDone = CompletableDeferred<Unit>()
        val serverDone = CompletableDeferred<Unit>()
        val serverHas = CompletableDeferred<Unit>()
        val handler: suspend QuicConnection.() -> Unit = {
            env.unread(this)
            handleStreams {
                val s = this
                if (s is QuicStream) {
                    s.read { skip() }.let { }
                    serverHas.complete(Unit)
                    if (first == StreamFirst.ClientResets || first == StreamFirst.ClientStops) clientDone.await()
                    s.receive.stop(code)
                    s.send.reset(code)
                    serverDone.complete(Unit)
                    if (first == StreamFirst.ServerStops || first == StreamFirst.ServerResets) clientDone.await()
                }
            }.let { }
        }
        env.serving(env.options(), handler) { listener ->
            val c = env.dial(listener.port)
            env.unread(c)
            val s = c.openStream().opened()
            s.say(PAYLOAD)
            serverHas.await()
            if (first == StreamFirst.ServerStops || first == StreamFirst.ServerResets) serverDone.await()
            s.send.reset(code)
            s.receive.stop(code)
            clientDone.complete(Unit)
            serverDone.await()
            c.close()
        }
    }

    /** A cache of the one ticket a server issued, handed to the next connect. */
    private class OneTicket : QuicSessionCache {
        val kept = CompletableDeferred<QuicSessionTicket>()

        override fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            kept.complete(ticket)
        }

        override fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private suspend fun zeroRtt(
        env: Env,
        second: ServerEarlyData,
    ) {
        val keys = QuicSessionTicketKeys.Shared(ticketKeyMaterial())
        val tls = coreTlsConfig().copy(sessionTicketKeys = keys)
        val cache = OneTicket()
        val firstOptions = env.options { it.copy(earlyData = ServerEarlyData.Accepted) }
        env.serving(firstOptions, env.echo, tls = tls) { listener ->
            val c = env.dial(listener.port, env.options { it.copy(sessionStore = QuicSessionStore.Supplied(cache)) })
            withTimeout(WAIT) { cache.kept.await() }
            c.close()
        }
        env.serving(env.options { it.copy(earlyData = second) }, env.echo, tls = tls) { listener ->
            val ticket = withTimeout(WAIT) { cache.kept.await() }
            val resume =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    val s = openStream().opened()
                    s.say(PAYLOAD)
                    s.finish().let { }
                }
            val c = env.dial(listener.port, env.options { it.copy(resumption = resume) })
            env.unread(c)
            c.close()
        }
    }

    /** A UDP relay between a client and one server, which can go silent or close: a peer that vanishes. */
    private class UdpProxy(
        serverPort: Int,
    ) : AutoCloseable {
        private val down = DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0))
        private val up = DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0)).connect(InetSocketAddress(LOOPBACK, serverPort))

        @Volatile private var silent = false

        @Volatile private var client: SocketAddress? = null

        val port: Int = (down.localAddress as InetSocketAddress).port

        init {
            relay("endings-proxy-down") {
                val buffer = ByteBuffer.allocate(PACKET)
                val from = down.receive(buffer)
                client = from
                buffer.flip()
                if (!silent) up.write(buffer)
            }
            relay("endings-proxy-up") {
                val buffer = ByteBuffer.allocate(PACKET)
                up.read(buffer)
                buffer.flip()
                val to = client
                if (!silent && to != null) down.send(buffer, to)
            }
        }

        private fun relay(
            name: String,
            step: () -> Unit,
        ) {
            Thread {
                try {
                    while (true) step()
                } catch (e: java.io.IOException) {
                    Unit
                }
            }.apply {
                isDaemon = true
                this.name = name
                start()
            }
        }

        fun silence() {
            silent = true
        }

        override fun close() {
            down.close()
            up.close()
        }
    }

    private fun ticketKeyMaterial() =
        BufferFactory
            .managed()
            .allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
            .apply {
                repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { writeByte((it * 7 + 3).toByte()) }
                resetForRead()
            }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val ALPN = Alpn("test")
        val N = System.getenv("ENDINGS_N")?.toIntOrNull() ?: 2
        const val WARM_UP = 3
        const val WIDTH = 8
        const val PAYLOAD = 1000
        const val WRITE_CHUNK = 16_384
        const val DATAGRAMS = 5
        const val BULK_CHUNKS = 16
        const val ADMISSION_CLIENTS = 6
        const val PACKET = 2048
        val WAIT = 60.seconds
        val ROUND_BOUND = 120.seconds
        const val WARM_NANOS = 3_000_000_000L
        const val SETTLE_NANOS = 15_000_000_000L
    }
}
