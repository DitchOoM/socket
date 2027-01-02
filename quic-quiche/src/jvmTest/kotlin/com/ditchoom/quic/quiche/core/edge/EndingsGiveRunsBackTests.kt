@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.AdmissionBounds
import com.ditchoom.quic.quiche.core.demux.FutureTokens
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.testing.AnotherTestsStillRunning
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.TapWindow
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * Every way a connection can end, driven through the public connect and bind over real loopback sockets, gives the process's
 * I/O pool back every run it took. The test's own buffers are freed (streams are written with the library's scoped write, a
 * datagram's payload is freed once sent), so a run still out after the connections ended is the library's.
 *
 * Every connection and listener takes its memory from a factory of its own over the process's pool ([OwnedFactory], named
 * `client#17`), so a run is told by who took it and where: once every round has returned and every listener has stopped, no
 * connection or listener holds a run, whatever the process held before. What the process keeps for its own life is not a
 * connection's and is named by what keeps it ([PoolOwner.ProcessLong]: the shared loops' own memory, the copy slots and spare send
 * batches they made on use, the bank of idle reads), each held to its documented maximum; the rest is [PoolOwner.Unnamed], which
 * may not be higher after the `4n` connections than after the `n`. The count is never the pool's total less another count: the
 * owners' runs are the pool's runs of one scan, and a red lists them. Each ending runs `n` connections and then `3n` more, with
 * and without datagrams sent both ways and never read. `ENDINGS_N` sets `n` for a bigger run.
 */
class EndingsGiveRunsBackTests {
    /** The window of this test's span: every run taken from the process's pool in it and still out is told by its take (`jvm-logs/unnamed-runs-*`). */
    private lateinit var window: TapWindow

    @Test
    fun everyWayAConnectionEndsGivesItsRunsBack() =
        TapWindow.open("endings", EndingsGiveRunsBackTests::class.java).use { opened ->
            window = opened
            endings()
        }

    private fun endings() =
        recordedBlocking(Dispatchers.IO) {
            OwnedFactory.forget()
            val only = System.getenv("ENDINGS_ONLY")
            val except = System.getenv("ENDINGS_EXCEPT")
            val all =
                listOf(false, true)
                    .flatMap { dg -> endings(Env(dg)) }
                    .filter { only == null || only.split('|').any { o -> it.name.contains(o) } }
                    .filter { except == null || except.split('|').none { o -> it.name.contains(o) } }
            val began = System.nanoTime()
            // All the endings at once, each against listeners of its own that stop with the phase: the pool's count is the sum of
            // them, and the time is the slowest ending's, not all of them added.
            val together = if (System.getenv("ENDINGS_SEQUENTIAL") != null) null else measure(all)
            if (together !=
                null
            ) {
                println(
                    "ENDINGS n=$N, ${all.size} endings at once: ${together.line()} in ${(System.nanoTime() - began) / 1_000_000} ms",
                )
            }
            if (together != null && !together.grew() && together.threw.isEmpty()) return@recordedBlocking
            // A run held after every connection and listener ended is named by its owner (the factory that took it, the place it
            // was taken, the thread), so nothing is measured again to find it. An ending that threw is named by its error. One at
            // a time, and a bisection of the endings, only when the endings were asked to run one after another.
            val rows = if (together == null) culprits(all, MAX_NAMED) else emptyList()
            if (together == null && rows.isEmpty()) return@recordedBlocking
            rows.forEach { println("ENDINGS ${it.line()}") }
            fail(
                "runs held after every connection and listener ended, an unnamed run more after ${4 * N} connections than after $N, " +
                    "a process-long owner over its maximum, or an ending that threw. ending | out after warm-up | after n | after 4n: " +
                    "${together?.line() ?: rows.map {
                        it.line()
                    }}${together?.over?.let { if (it.isEmpty()) "" else "; over: $it" } ?: ""}; " +
                    "${(together?.last?.owners ?: PoolOwners.snapshot()).let {
                        it.describe() + "\n" +
                            window.record("after the last phase", it, NAMED_IN_THE_MESSAGE) + "\n" +
                            it.agreement(
                                OwnedFactory.seatsSaid(),
                            )
                    }}",
            )
        }

    /**
     * The endings of [group] that keep runs, found by halving: a group that does not grow holds none, one that does is split
     * until a single ending is left. Stops after [limit] are named, so a run where everything leaks costs a few measures and not
     * one per ending.
     */
    private suspend fun culprits(
        group: List<Ending>,
        limit: Int,
    ): List<Row> {
        val named = ArrayList<Row>()

        suspend fun walk(part: List<Ending>) {
            if (named.size >= limit || part.isEmpty()) return
            val row = measure(part)
            if (!row.grew() && row.threw.isEmpty()) return
            if (part.size == 1) {
                named += row
                return
            }
            val half = part.size / 2
            walk(part.subList(0, half))
            walk(part.subList(half, part.size))
        }
        walk(group)
        return named
    }

    // ---- the measure ----

    private class Row(
        val name: String,
        val warm: Int,
        val afterN: Int,
        val after4n: Int,
        val threw: Set<String> = emptySet(),
        val errors: List<String> = emptyList(),
        /** Who held the runs when the last connection had ended, and what that is against each owner's maximum. */
        val last: Reading? = null,
        val over: List<String> = emptyList(),
        /** The runs no owner of the process names that are out above where the ending began, at its end and after n. */
        val unnamedGrowth: Int = 0,
    ) {
        /** A hold that outlived every connection and listener, an unnamed run more after 4n than after n, or a process-long owner over its maximum. */
        fun grew() = unnamedGrowth > 0 || (last?.owners?.takers?.isNotEmpty() ?: false) || over.isNotEmpty()

        fun line() = "$name | $warm | $afterN | $after4n${if (errors.isEmpty()) "" else " | threw ${errors.take(4)}"}"
    }

    /** What the pool's runs were held by at one moment, as the counts the wait compares. */
    private class Reading(
        val owners: PoolOwners,
    ) {
        val takers: Int = owners.takers.size
        val unnamed: Int = owners.unnamed

        fun same(other: Reading) = takers == other.takers && unnamed == other.unnamed
    }

    /**
     * Plays [endings] at the same time in three phases (the warm-up, [N] connections each, then 3 [N] more), every phase against
     * listeners of its own that are stopped when it ends, so the count read after a phase has no live connection in it. The
     * count after the warm-up is the process's own (loops, caches); a phase that keeps runs per connection ends higher after 4n
     * than after n.
     */
    private suspend fun measure(endings: List<Ending>): Row {
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val threw =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<String>()
        // This run's own tallies: every listener and connect of every phase runs under them, so they hold nothing another test made.
        val ledgers = Ledgers()

        suspend fun phase(
            count: Int,
            from: Int,
        ) = withContext(ledgers) {
            endings
                .map { e ->
                    async {
                        val began = System.nanoTime()
                        try {
                            e.play(count, from)
                            val took = (System.nanoTime() - began) / 1_000_000
                            if (took > SLOW_MS) println("ENDINGS slow: ${e.name} took $took ms for $count connections")
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            if (System.getenv("ENDINGS_RETHROW") != null) throw t
                            threw += e.name
                            errors += "${e.name}: ${t.message?.take(200)}"
                        }
                    }
                }.awaitAll()
        }
        val base = reading().unnamed
        window.line("phase 1 (warm-up) begins; $base unnamed runs out before it")
        phase(WARM_UP, 0)
        val warm = quiet(ledgers)
        window.record("after the warm-up", warm.owners, NAMED_IN_THE_LOG)
        phase(N, WARM_UP)
        val afterN = quiet(ledgers)
        window.record("after phase 2 ($N connections each)", afterN.owners, NAMED_IN_THE_LOG)
        // The last phase, with the runs a planted taker adds to it when asked (the proof that such a run is named): one taken outside
        // any factory by this test, or one taken by a coroutine of another test class.
        coroutineScope {
            when (PLANT) {
                "last" -> planted += BufferPool.io.allocate(64.bytes)
                "foreign" -> AnotherTestsStillRunning().also { foreign = it }.leakOneIn(GlobalScope).join()
            }
            phase(3 * N, WARM_UP + N)
        }
        window.record("when the last phase ended, before settling", reading().owners, NAMED_IN_THE_LOG)
        val last = settle(ledgers)
        window.record("after the last phase settled", last.owners, NAMED_IN_THE_LOG)
        return Row(
            name = endings.singleOrNull()?.name ?: "all ${endings.size}",
            warm = warm.takers + warm.unnamed - base,
            afterN = afterN.takers + afterN.unnamed - base,
            after4n = last.takers + last.unnamed - base,
            threw = threw.toSet(),
            errors = errors.toList(),
            last = last,
            over = last.owners.overTheirMaximum(OwnedFactory.created()),
            unnamedGrowth = last.unnamed - afterN.unnamed,
        )
    }

    private suspend fun Ending.play(
        count: Int,
        from: Int,
    ) {
        when (this) {
            is Ending.OnServer ->
                // The permit is taken before the bound of any round starts, so waiting for it is never a round's time.
                listeners.withPermit {
                    env.serving(serverOptions, handler) { listener ->
                        batches(count, width, listenerPerRound = false) { round(this, listener.port.number, from + it) }
                    }
                }
            is Ending.Alone -> batches(count, width, listenerPerRound = true) { round(this, from + it) }
        }
    }

    /**
     * Every listener costs the process about 3 MB of direct memory for its loop's buffers (measured, the same on both
     * backends), and a JDK 21 test JVM's direct memory is capped: the endings together hold at most [LISTENERS_AT_ONCE]
     * listeners, whichever of them are running, so the peak is a number of listeners and not of endings. A listener's permit
     * is taken before the round's own time bound starts and held for the listener's life.
     */
    private val listeners = Semaphore(LISTENERS_AT_ONCE)

    private suspend fun batches(
        count: Int,
        width: Int,
        listenerPerRound: Boolean,
        round: suspend CoroutineScope.(Int) -> Unit,
    ) {
        for (from in 0 until count step width) {
            coroutineScope {
                (from until minOf(count, from + width))
                    .map { i ->
                        async {
                            if (listenerPerRound) {
                                listeners.withPermit { withTimeout(ROUND_BOUND) { coroutineScope { round(i) } } }
                            } else {
                                withTimeout(ROUND_BOUND) { coroutineScope { round(i) } }
                            }
                        }
                    }.awaitAll()
            }
        }
    }

    private fun reading(): Reading = Reading(PoolOwners.snapshot())

    /**
     * What holds the pool's runs once nothing is running (every round returned, every listener stopped): read once every
     * connection the phases made has been released, which the run's own ledger says (every connection it made is released): a connection is released on its loop after
     * its end, with the runs it took going back to the pool in that release. A release that never comes is answered after the guard,
     * which only a failure reaches, with who holds the runs.
     */
    private suspend fun quiet(ledgers: Ledgers): Reading {
        awaitReleased(ledgers)
        return reading()
    }

    /** Waits for the same event as [quiet] and answers what is held then, the target's unnamed runs being what the process may keep. */
    private suspend fun settle(ledgers: Ledgers): Reading {
        awaitReleased(ledgers)
        return reading()
    }

    private suspend fun awaitReleased(ledgers: Ledgers) {
        withTimeoutOrNull(HANG_GUARD) { ledgers.conns.unreleased.first { it == 0 } }
    }

    // ---- the environment ----

    private class Boom : RuntimeException("boom")

    private class Env(
        val datagrams: Boolean,
    ) {
        /** The memory of what a call opens: a factory of its own over the process's pool, named [role] and a number, so the runs it holds are told by name. */
        fun config(role: String): TransportConfig = OwnedFactory.config(role)

        fun options(
            idle: Duration = 30.seconds,
            tweak: (QuicClientOptions) -> QuicClientOptions = { it },
        ): QuicClientOptions =
            tweak(
                coreTestOptions
                    .withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout)
                    .withDatagrams(if (datagrams) DatagramSupport.Enabled(DatagramOptions.Default) else DatagramSupport.Disabled),
            )

        suspend fun <R> serving(
            options: QuicServerOptions,
            handler: suspend QuicConnection.() -> Unit,
            host: String = LOOPBACK,
            tls: QuicTlsConfig = platformTlsConfig(),
            block: suspend (QuicListener<QuicConnection>) -> R,
        ): R =
            bindQuic(Quiche, BindTo.at(IpAddress(host), LocalPort.Ephemeral), ALPN, tls, options, config = config("server")) {
                val listener = this
                coroutineScope {
                    val serving =
                        launch {
                            serve {
                                if (PLANT == "server") planted += BufferPool.io.allocate(64.bytes)
                                handler()
                            }
                        }
                    try {
                        block(listener)
                    } finally {
                        listener.closeAll()
                        serving.join()
                    }
                }
            }.orReturn { fail("not bound: $it") }

        /** The owner of what [dial] connects: it lives with this environment, and each test closes its own connections. */
        private val dialOwnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val dialOwner: CompletableDeferred<ConnectionScope> by lazy {
            CompletableDeferred<ConnectionScope>().also { ready ->
                dialOwnerScope.launch { connectionScope { ready.complete(this).also { awaitCancellation() } } }
            }
        }

        suspend fun dial(
            port: Int,
            options: QuicClientOptions = options(),
        ): QuicConnection =
            dialOwner
                .await()
                .connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options, config("client"))
                .orReturn { fail("not connected: $it") }
                .also {
                    if (PLANT == "client") planted += BufferPool.io.allocate(64.bytes)
                }

        /** Sends [DATAGRAMS] datagrams that nobody reads, when the ending runs with datagrams. */
        suspend fun unread(connection: QuicConnection) {
            if (!datagrams) return
            repeat(DATAGRAMS) {
                val payload = connection.bufferFactory.allocate(64.bytes)
                repeat(64) { payload.writeByte(it.toByte()) }
                payload.resetForRead()
                connection.datagrams
                    .negotiated()
                    .send(payload)
                    .let { }
                payload.freeIfNeeded()
            }
        }

        val echo: suspend QuicConnection.() -> Unit = {
            unread(this)
            acceptReplaySafe { s, _ -> s.readEach { s.write(this).let { } } }.let { }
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

        /** Reads nothing at first, so the peer's writes wait on flow control, and then everything. */
        val readsLate: suspend QuicConnection.() -> Unit = {
            unread(this)
            delay(50.milliseconds)
            acceptReplaySafe { s, _ -> s.readEach { skip() } }.let { }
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

    /**
     * A connection that ended by itself (the peer or the idle timeout) still holds the stream bytes and datagrams nobody read until
     * the caller's close(): the contract of connect, close and awaitEnd. Measured: 5 unread datagrams kept 5 buffers per
     * connection until this close, so every ending that ends by itself closes here.
     */
    private suspend fun QuicConnection.endsAndCloses() {
        withTimeout(WAIT) { awaitEnd() }
        close().let { }
    }

    private suspend fun <S> Outcome<S, StreamNotOpened>.opened(): S = getOrElse { fail("no stream: $it") }

    private suspend fun QuicConnection.openUnlessIdledOut(): QuicStream? = open().openedUnlessIdledOut()

    private suspend fun QuicConnection.echoOnce() {
        val s = open().opened()
        s.say(PAYLOAD)
        s.hear(PAYLOAD)
        s.closeWrite().let { }
    }

    /**
     * [echoOnce] on a connection whose idle timeout is a second of real time: on a machine that stands still for that long it is over before the stream opens.
     * It ended as its row says, only earlier, and its runs are counted like the others'. Every other reason for no stream fails.
     */
    private suspend fun QuicConnection.echoUnlessIdledOut() {
        val s = openUnlessIdledOut() ?: return
        s.sayAnyway(PAYLOAD)
        s.hear(PAYLOAD)
        s.closeWrite().let { }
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
            val serverOptions: QuicServerOptions,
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
        val serverOptions = env.options().forServer()
        val shortIdle = env.options(idle = 1.seconds)

        fun onServer(
            name: String,
            handler: suspend QuicConnection.() -> Unit = env.echo,
            options: QuicServerOptions = serverOptions,
            round: suspend CoroutineScope.(Int, Int) -> Unit,
        ) = Ending.OnServer(name, env, options, handler, round = round)

        return listOf(
            onServer("close by client, graceful") { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.echoOnce()
                c.close()
            },
            onServer("close by client, immediate") { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                c.echoOnce()
                c.abort(QuicAppErrorCode(0))
            },
            onServer(
                "close by server",
                handler = {
                    env.unread(this)
                    val connection = this
                    acceptEachStream {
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
                val job =
                    launch {
                        connectQuic(
                            Quiche,
                            Dial(LOOPBACK, port),
                            ALPN,
                            env.options(),
                            env.config("client"),
                        ) { awaitCancellation() }
                    }
                delay((i % 4).milliseconds)
                job.cancelAndJoin()
            },
            onServer("caller cancelled while reading", handler = env.holds) { port, _ ->
                val inside = CompletableDeferred<Unit>()
                val job =
                    launch {
                        connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, env.options(), env.config("client")) {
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
            // All of it fits the peer's window, so it is acknowledged and the close is quick. One chunk past the window would wait, unread, for
            // the close's ten seconds, which is right and no business of this test.
            onServer("caller cancelled while writing", handler = env.holds) { port, _ ->
                val inside = CompletableDeferred<Unit>()
                val job =
                    launch {
                        connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, env.options(), env.config("client")) {
                            env.unread(this)
                            openStream {
                                repeat(CHUNKS_IN_THE_WINDOW) { n ->
                                    if (n == CHUNKS_IN_THE_WINDOW / 2) inside.complete(Unit)
                                    sayAnyway(WRITE_CHUNK)
                                }
                                awaitCancellation()
                            }.let { }
                        }
                    }
                inside.await()
                job.cancelAndJoin()
            },
            onServer("caller cancelled while its write waits for a peer that reads late", handler = env.readsLate) { port, _ ->
                val inside = CompletableDeferred<Unit>()
                val job =
                    launch {
                        connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, env.options(), env.config("client")) {
                            env.unread(this)
                            openStream {
                                var n = 0
                                while (true) {
                                    if (n++ == CHUNKS_IN_THE_WINDOW) inside.complete(Unit)
                                    sayAnyway(WRITE_CHUNK)
                                }
                            }.let { }
                        }
                    }
                inside.await()
                job.cancelAndJoin()
            },
            Ending.OnServer(
                "caller cancelled while opening",
                env,
                env.options { it.withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1u))) }.forServer(),
                env.holds,
            ) { port, _ ->
                val held = CompletableDeferred<Unit>()
                val job =
                    launch {
                        connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, env.options(), env.config("client")) {
                            env.unread(this)
                            val first = open().opened()
                            first.sayAnyway(1)
                            held.complete(Unit)
                            open().opened()
                        }
                    }
                held.await()
                delay(20.milliseconds)
                job.cancelAndJoin()
            },
            onServer("connect refused (nobody listening)") { _, _ ->
                // A socket nobody reads, held for the round: a port freed first can be taken by another ending's listener (they run at
                // once), and the connect would reach it.
                DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0)).use { silent ->
                    val port = (silent.localAddress as InetSocketAddress).port
                    connectionScope {
                        connectQuic(
                            Quiche,
                            Dial(LOOPBACK, port),
                            ALPN,
                            env.options { it.withHandshakePolicy(HandshakePolicy.Bounded(300.milliseconds)) },
                            env.config("client"),
                        ).fold({ fail("connected to nobody") }, { })
                    }
                }
            },
            onServer("certificate check fails") { port, _ ->
                connectionScope {
                    connectQuic(
                        Quiche,
                        Dial(LOOPBACK, port),
                        ALPN,
                        env.options { it.withCertificateCheck(CertificateCheck.Required.Default) },
                        env.config("client"),
                    ).fold({ fail("connected past a failing check") }, { })
                }
            },
            onServer("no common protocol") { port, _ ->
                connectionScope {
                    connectQuic(Quiche, Dial(LOOPBACK, port), Alpn("other"), env.options(), env.config("client"))
                        .fold({ fail("connected with no common protocol") }, { })
                }
            },
            Ending.OnServer("peer goes silent, idle timeout ends it", env, shortIdle.forServer(), env.echo) { port, _ ->
                UdpProxy(port).use { proxy ->
                    val c = env.dial(proxy.port, shortIdle)
                    env.unread(c)
                    c.echoUnlessIdledOut()
                    proxy.silence()
                    c.endsAndCloses()
                }
            },
            Ending.OnServer("peer's socket closes, idle timeout ends it", env, shortIdle.forServer(), env.echo) { port, _ ->
                val proxy = UdpProxy(port)
                val c = env.dial(proxy.port, shortIdle)
                env.unread(c)
                c.echoUnlessIdledOut()
                proxy.close()
                c.endsAndCloses()
            },
            Ending.Alone("server stopped with connections open", env) { _ ->
                env.serving(serverOptions, env.echo) { listener ->
                    val cs =
                        List(3) {
                            env.dial(listener.port.number).also { c ->
                                env.unread(c)
                                c.echoOnce()
                            }
                        }
                    listener.closeAll()
                    cs.forEach { it.endsAndCloses() }
                }
            },
            Ending.Alone("server stopped while connections linger", env) { _ ->
                val released = CompletableDeferred<Unit>()
                val lingering =
                    env.options(idle = 1.seconds) {
                        it.withCloseLinger((QuicCloseLinger.UntilPeerDone.of(60.seconds) as QuicCloseLinger.UntilPeerDone.Made.Ok).linger)
                    }
                env.serving(lingering.forServer(), {
                    env.unread(this)
                    released.await()
                }) { listener ->
                    UdpProxy(listener.port.number).use { proxy ->
                        val c = env.dial(proxy.port, shortIdle)
                        env.unread(c)
                        proxy.silence()
                        released.complete(Unit)
                        listener.closeAll()
                        c.endsAndCloses()
                    }
                }
            },
            Ending.Alone("client and server close at the same moment, graceful", env) { _ -> bothClose(env, Shutdown.Graceful()) },
            Ending.Alone("client and server close at the same moment, immediate", env) { _ -> bothClose(env, Shutdown.Immediate) },
            Ending.Alone("stream: client resets, server stops after", env) { _ -> streamEnds(env, StreamFirst.ClientResets) },
            Ending.Alone("stream: server stops, client resets after", env) { _ -> streamEnds(env, StreamFirst.ServerStops) },
            Ending.Alone("stream: server resets, client stops after", env) { _ -> streamEnds(env, StreamFirst.ServerResets) },
            Ending.Alone("stream: client stops, server resets after", env) { _ -> streamEnds(env, StreamFirst.ClientStops) },
            Ending.Alone("0-RTT accepted", env) { _ -> zeroRtt(env, EarlyDataRule.Accepted) },
            Ending.Alone("0-RTT rejected", env) { _ -> zeroRtt(env, EarlyDataRule.Refused) },
            // Short idle timeout: with the default one the server's connection stays up until it fires (another agent looks into why).
            onServer("bulk transfer cut off in the middle", options = shortIdle.forServer()) { port, _ ->
                val c = env.dial(port)
                env.unread(c)
                // The server's idle timeout is a second, and the connection has it from the handshake: a client that stood still for that long has no stream.
                val s = c.openUnlessIdledOut() ?: return@onServer c.abort(QuicAppErrorCode(0))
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
                c.abort(QuicAppErrorCode(0))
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
                // Behind a relay: the server that comes back has a port of its own. Binding the freed port again would race every
                // other ending's bind of port 0.
                val first = CompletableDeferred<Int>()
                val gone = CompletableDeferred<Unit>()
                coroutineScope {
                    val restarted =
                        launch {
                            env.serving(env.options().forServer(), env.echo) { listener ->
                                first.complete(listener.port.number)
                                gone.await()
                            }
                        }
                    UdpProxy(first.await()).use { proxy ->
                        val c = env.dial(proxy.port, env.options(idle = 5.seconds))
                        env.unread(c)
                        c.echoOnce()
                        gone.complete(Unit)
                        restarted.join()
                        env.serving(env.options().forServer(), env.echo) { back ->
                            proxy.serverIs(back.port.number)
                            c.openStream { sayAnyway(PAYLOAD) }.let { }
                            c.endsAndCloses()
                        }
                    }
                }
            },
            Ending.Alone("server over its admission limit", env) { _ ->
                withCoreServer(
                    realClock,
                    config = ServerConfig(admission = AdmissionBounds(perPass = 1, inProgress = 1), clocks = realClock.clocks),
                    options = env.options().forServer(),
                    onConnection = { core -> core.public().acceptEachStream { if (this is QuicStream) readEach { write(this).let { } } } },
                ) { server ->
                    coroutineScope {
                        List(ADMISSION_CLIENTS) {
                            async {
                                connectionScope {
                                    connectQuic(
                                        Quiche,
                                        Dial(LOOPBACK, server.port),
                                        ALPN,
                                        env.options { o -> o.withHandshakePolicy(HandshakePolicy.Bounded(2.seconds)) },
                                        env.config("client"),
                                    ).fold({ c ->
                                        c.echoOnce()
                                        c.close()
                                    }, { })
                                }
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
        val dg = DatagramSupport.Enabled(DatagramOptions.Default)
        withCoreServer(
            realClock,
            config = ServerConfig(addressValidation = validation, futureTokens = tokens, clocks = realClock.clocks),
            options = env.options { it.withDatagrams(if (serverDatagrams) dg else DatagramSupport.Disabled) }.forServer(),
            onConnection = { core -> core.public().acceptEachStream { if (this is QuicStream) readEach { write(this).let { } } } },
        ) { server ->
            repeat(2) {
                val c = env.dial(server.port, env.options { it.withDatagrams(if (clientDatagrams) dg else DatagramSupport.Disabled) })
                c.echoOnce()
                c.close()
            }
        }
    }

    private suspend fun bothClose(
        env: Env,
        choice: Shutdown,
    ) {
        val serverReady = CompletableDeferred<Unit>()
        val clientReady = CompletableDeferred<Unit>()
        env.serving(env.options().forServer(), {
            env.unread(this)
            serverReady.complete(Unit)
            clientReady.await()
            endedAs(choice).let { }
        }) { listener ->
            val c = env.dial(listener.port.number)
            env.unread(c)
            serverReady.await()
            clientReady.complete(Unit)
            c.endedAs(choice).let { }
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
            acceptEachStream {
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
        env.serving(env.options().forServer(), handler) { listener ->
            val c = env.dial(listener.port.number)
            env.unread(c)
            val s = c.open().opened()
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

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            kept.complete(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private suspend fun zeroRtt(
        env: Env,
        second: EarlyDataRule,
    ) {
        val keys = QuicSessionTicketKeys.Shared(ticketKeyMaterial())
        val tls = coreTlsConfig().withSessionTicketKeys(keys)
        val cache = OneTicket()
        val firstOptions = env.options().forServer().withEarlyDataRule(EarlyDataRule.Accepted)
        env.serving(firstOptions, env.echo, tls = tls) { listener ->
            val c = env.dial(listener.port.number, env.options { it.withSessionStore(QuicSessionStore.Supplied(cache)) })
            withTimeout(WAIT) { cache.kept.await() }
            c.close()
        }
        env.serving(env.options().forServer().withEarlyDataRule(second), env.echo, tls = tls) { listener ->
            val ticket = withTimeout(WAIT) { cache.kept.await() }
            val resume =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    val s = open().opened()
                    s.say(PAYLOAD)
                    s.closeWrite().let { }
                }
            val c = env.dial(listener.port.number, env.options { it.withResumption(resume) })
            env.unread(c)
            c.close()
        }
    }

    /** A UDP relay between a client and one server, which can go silent or close: a peer that vanishes. */
    private class UdpProxy(
        serverPort: Int,
    ) : AutoCloseable {
        private val down = DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0))
        private val up = DatagramChannel.open().bind(InetSocketAddress(LOOPBACK, 0))

        @Volatile private var server = InetSocketAddress(LOOPBACK, serverPort)

        @Volatile private var silent = false

        @Volatile private var client: SocketAddress? = null

        val port: Int = (down.localAddress as InetSocketAddress).port

        init {
            relay("endings-proxy-down") {
                val buffer = ByteBuffer.allocate(PACKET)
                val from = down.receive(buffer)
                client = from
                buffer.flip()
                if (!silent) up.send(buffer, server)
            }
            relay("endings-proxy-up") {
                val buffer = ByteBuffer.allocate(PACKET)
                up.receive(buffer)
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

        /** The server behind the relay is now the one on [port]. */
        fun serverIs(port: Int) {
            server = InetSocketAddress(LOOPBACK, port)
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

        /** Listeners the endings hold at once, whichever endings they are: about 3 MB of direct memory each. */
        const val LISTENERS_AT_ONCE = 16
        val N = System.getenv("ENDINGS_N")?.toIntOrNull() ?: 2
        const val WARM_UP = 3
        const val WIDTH = 8
        const val PAYLOAD = 1000
        const val WRITE_CHUNK = 16_384

        /** The writes of [WRITE_CHUNK] that fill the default window of a stream the client opens, 1 MiB. */
        const val CHUNKS_IN_THE_WINDOW = 64
        const val DATAGRAMS = 5
        const val BULK_CHUNKS = 16
        const val ADMISSION_CLIENTS = 6
        const val PACKET = 2048
        val WAIT = 60.seconds
        val ROUND_BOUND = 120.seconds
        const val MAX_NAMED = 3

        /** Unnamed runs taken in the window that a failure's message lists; the log has every one. */
        const val NAMED_IN_THE_MESSAGE = 40
        const val NAMED_IN_THE_LOG = 0
        const val SLOW_MS = 1500

        /**
         * `ENDINGS_PLANT=last|foreign` plants one run outside every factory in the last phase, taken by this test or by a coroutine of another test class: the proof that such a run is named, with its place, and told as foreign or not.
         * `ENDINGS_PLANT=client|server` leaks one pool buffer per connection on that side (a connection dialled, or one accepted):
         * the proof that this test goes red on a leak of one buffer per connection. Never set in a normal run.
         */
        val PLANT: String? = System.getenv("ENDINGS_PLANT")

        /** Where the planted leak is held, so nothing frees it. */
        val planted = java.util.concurrent.CopyOnWriteArrayList<Any>()

        /** The planted taker of another test, kept so its run stays held. */
        @Volatile var foreign: AnotherTestsStillRunning? = null

        /** Bounds a release that never comes; only a failure reaches it. */
        val HANG_GUARD = 15.seconds
    }
}
