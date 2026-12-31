package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.read
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.io.write
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.JDK_BOXED_HANDLES_PER_OP
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.write
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Job
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What the public 5.0 path costs, by the client's loop and caller threads' exact allocation counters, over a core
 * server. A 64-byte echo through [QuicConnection.openStream], `StreamOpen`, [com.ditchoom.quic.QuicSendStream.write]
 * and the scoped [com.ditchoom.quic.QuicReceiveStream.read] is measured against the internal path
 * [CoreQuicAllocationTests] gates, in the same run (the internal rows are printed only), with the caller dispatcher's
 * resumes. The shapes alpha01 ships are gated per operation: an echo on one stream, a new stream per echo with
 * `writeAndFinish`, and a 16 MiB download read by suspend reads.
 */
class PublicPathAllocationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    /** The loop of the connection [connect] made last. */
    private lateinit var gated: GatedLoop

    @AfterTest
    fun closeLoops() = loops.close()

    /** Takes every byte it is lent and counts them. */
    private class Take {
        var bytes = 0L

        fun all(buffer: ReadBuffer) {
            bytes += buffer.remaining()
            buffer.position(buffer.limit())
        }

        /** Takes [count] of the bytes and leaves the rest unread. */
        fun some(
            buffer: ReadBuffer,
            count: Int,
        ) {
            if (buffer.remaining() < count) fail("lent ${buffer.remaining()} B, fewer than the $count to take")
            bytes += count
            buffer.position(buffer.position() + count)
        }
    }

    @Test
    fun anEchoOnOneStreamThroughThePublicPathAllocatesNoMoreThanItsGate() =
        measure(PublicOneStream, loopGate = loopGateOfThisStack(LOOP_GATE, JDK_LOOP_GATE_ONE), callerGate = PUBLIC_CALLER_GATE_ONE)

    @Test
    fun anEchoOnANewStreamThroughThePublicPathAllocatesNoMoreThanItsGate() =
        measure(PublicNewStream, loopGate = loopGateOfThisStack(LOOP_GATE_NEW, JDK_LOOP_GATE_NEW), callerGate = PUBLIC_CALLER_GATE_NEW)

    @Test
    fun theInternalPathsEchoesAreReportedBesideThem() {
        measure(InternalOneStream, loopGate = Int.MAX_VALUE, callerGate = Int.MAX_VALUE)
        measure(InternalNewStream, loopGate = Int.MAX_VALUE, callerGate = Int.MAX_VALUE)
    }

    @Test
    fun anEchoOnOneStreamWithTheSuspendReadAndTheQueuedWrite() = echoOnOneStream(Observed.No)

    /** The same echo with an observer on both connections: the observer costs the loop and the caller nothing per echo. */
    @Test
    fun anEchoOnOneStreamObservedAllocatesWhatItDoesUnobserved() = echoOnOneStream(Observed.Yes)

    private fun echoOnOneStream(observed: Observed) =
        measured(observed) { port ->
            val connection = connect(port, observed)
            val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
            val payload = payloadOf(ECHO)
            val take = Take()

            suspend fun one() {
                payload.position(0)
                if (!send.unmoved(payload)) fail("the ping was not written")
                val until = take.bytes + ECHO
                while (take.bytes < until) readOrFail(receive, take)
            }
            repeat(ECHO_WARM_UP) { one() }
            val row =
                rowOf(Thread.currentThread().id, ECHO_ROUNDS) {
                    repeat(ECHOES / ECHO_ROUNDS) { one() }
                    (ECHOES / ECHO_ROUNDS).toLong()
                }
            report("echo 64 B on one stream, write then suspend reads of the reply, per echo$observed", row)
            send.closeWrite()
            row.gate(ECHO_CALLER_GATE, ECHO_LOOP_GATE)
        }

    @Test
    fun aNewStreamPerEchoWithTheSuspendReadAndTheQueuedWrite() =
        measured { port ->
            val connection = connect(port)
            val payload = payloadOf(ECHO)
            val take = Take()

            suspend fun one() {
                val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
                payload.position(0)
                if (!send.unmoved(payload, SendEnd.Finish)) fail("the request was not written")
                while (true) {
                    when (val read = receive.read { take.all(unguarded()) }.fold({ Unit }, { it })) {
                        is End.PeerFinished -> return
                        is Unit -> Unit
                        else -> fail("the echo ended with $read")
                    }
                }
            }
            repeat(NEW_WARM_UP) { one() }
            val row =
                rowOf(Thread.currentThread().id, ECHO_ROUNDS) {
                    repeat(NEW_STREAMS / ECHO_ROUNDS) { one() }
                    (NEW_STREAMS / ECHO_ROUNDS).toLong()
                }
            report("new stream per echo (open, writeAndFinish, suspend reads to the end), per stream", row)
            row.gate(NEW_CALLER_GATE, NEW_LOOP_GATE)
        }

    @Test
    fun anEchoOnOneStreamWithKeepingReadsThatLeaveHalfForTheNext() =
        measured { port ->
            val connection = connect(port)
            val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
            val payload = payloadOf(ECHO)
            val take = Take()

            suspend fun one() {
                payload.position(0)
                if (!send.unmoved(payload)) fail("the ping was not written")
                // The whole reply in one piece, half of it left: the second read is lent what the first kept.
                receive.read(atLeast = ECHO) { take.some(unguarded(), ECHO / 2) }.getOrElse { fail("the stream ended: $it") }
                receive.read { take.some(unguarded(), ECHO / 2) }.getOrElse { fail("the stream ended: $it") }
            }
            repeat(ECHO_WARM_UP) { one() }
            val before = take.bytes
            val row =
                rowOf(Thread.currentThread().id, ECHO_ROUNDS) {
                    repeat(ECHOES / ECHO_ROUNDS) { one() }
                    (ECHOES / ECHO_ROUNDS).toLong()
                }
            if (take.bytes - before != ECHOES.toLong() * ECHO) fail("the keeping reads took ${take.bytes - before} B")
            report("echo 64 B on one stream, write then two keeping reads of half the reply each, per echo", row)
            send.closeWrite()
            row.gate(KEEPING_ECHO_CALLER_GATE, ECHO_LOOP_GATE)
        }

    @Test
    fun aNewStreamPerEchoWithKeepingReadsToTheEnd() =
        measured { port ->
            val connection = connect(port)
            val payload = payloadOf(ECHO)
            val take = Take()

            suspend fun one() {
                val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
                payload.position(0)
                if (!send.unmoved(payload, SendEnd.Finish)) fail("the request was not written")
                while (true) {
                    when (val read = receive.read { take.all(unguarded()) }.fold({ Unit }, { it })) {
                        is End.PeerFinished -> return
                        is Unit -> Unit
                        else -> fail("the echo ended with $read")
                    }
                }
            }
            repeat(NEW_WARM_UP) { one() }
            val row =
                rowOf(Thread.currentThread().id, ECHO_ROUNDS) {
                    repeat(NEW_STREAMS / ECHO_ROUNDS) { one() }
                    (NEW_STREAMS / ECHO_ROUNDS).toLong()
                }
            report("new stream per echo (open, writeAndFinish, keeping reads to the end), per stream", row)
            row.gate(KEEPING_NEW_CALLER_GATE, NEW_LOOP_GATE)
        }

    @Test
    fun aDownloadReadWithTheSuspendRead() = download(Observed.No)

    /** The same download with an observer on both connections. */
    @Test
    fun aDownloadReadObservedAllocatesWhatItDoesUnobserved() = download(Observed.Yes)

    private fun download(observed: Observed) =
        measured(observed) { port ->
            val connection = connect(port, observed)
            val (send, receive) = connection.open().getOrElse { fail("not opened: $it") }
            if (!send.unmoved(byteOf(DOWNLOAD), SendEnd.Finish)) fail("the request was not written")
            val take = Take()
            var reads = 0L
            while (take.bytes < WARM_BYTES) {
                readOrFail(receive, take)
                reads++
            }
            // Rounds, the smallest gated: a connection's flight rings grow by doubling to their capacity (once, ~70 KB on the
            // loop) as records arrive, which a slow caller's few reads can land in the window, as a JIT request's strings can
            // (jit-compile-request-charges-alloc-gates). A per-read allocation is in every round, the growth in the first.
            var measuredReads = 0L
            val round = (TOTAL - WARM_BYTES) / DOWNLOAD_ROUNDS
            val row =
                rowOf(Thread.currentThread().id, DOWNLOAD_ROUNDS) { n ->
                    val roundReads = reads
                    while (take.bytes < WARM_BYTES + round * (n + 1)) {
                        readOrFail(receive, take)
                        reads++
                    }
                    measuredReads += reads - roundReads
                    reads - roundReads
                }
            report("16 MiB one way, per suspend read ($measuredReads reads)$observed", row)
            row.gate(DOWNLOAD_CALLER_GATE, DOWNLOAD_LOOP_GATE)
        }

    /**
     * Another client loop of the process allocates in every round (it dials a connection): that is on its thread, and not in this
     * connection's number. The gate used to sum every thread named as a client loop, which held an earlier test's closing loop too.
     */
    @Test
    fun whatAnotherClientLoopAllocatesIsNotThisConnections() =
        measured { port ->
            val others = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                connectCore(realClock, port, loops = others, factory = BufferPool.io)
                val (send, receive) = connect(port).open().getOrElse { fail("not opened: $it") }
                val payload = payloadOf(ECHO)
                val take = Take()

                suspend fun one() {
                    if (!send.unmoved(payload)) fail("the ping was not written")
                    val until = take.bytes + ECHO
                    while (take.bytes < until) readOrFail(receive, take)
                }
                repeat(ECHO_WARM_UP) { one() }
                val row =
                    rowOf(Thread.currentThread().id, FOREIGN_ROUNDS) {
                        repeat(FOREIGN_ECHOES) { one() }
                        connectCore(realClock, port, loops = others, factory = BufferPool.io)
                        FOREIGN_ECHOES.toLong()
                    }
                println(
                    "[public path allocation] beside a loop that dials: loop %.1f B/op, every client thread %.1f".format(
                        row.loop,
                        row.rounds.everyClientThread(),
                    ),
                )
                assertTrue(
                    row.rounds.everyClientThread() > row.loop,
                    "the other loop allocates in every round, and only the sum of all counts it" + row.rounds.evidence(),
                )
                assertTrue(row.loop <= stackLoopGate(ECHO_LOOP_GATE), "loop ${row.loop} B/op" + row.rounds.evidence())
            } finally {
                others.close()
            }
        }

    /**
     * Every object the caller's thread allocates in [BREAKDOWN_ECHOES] echoes of [path], by class and the call that made
     * it, per echo. Exact only without TLABs (`-PallocTestJvmArgs=-XX:-UseTLAB`), where JFR records every allocation as
     * an outside-TLAB event; a run with TLABs answers how to get it instead. Printed when a gate fails.
     */
    private fun breakdownOf(path: Path): String {
        val tlab =
            ManagementFactory
                .getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
                .getVMOption("UseTLAB")
                .value
        if (tlab == "true") return "rerun with -PallocTestJvmArgs=-XX:-UseTLAB for every object this echo allocates"
        val out = StringBuilder()
        recordedBlocking {
            CoreQuicAllocationTests().withClosingEchoServer { port ->
                val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                val dispatcher = CountingDispatcher(CALLER_THREAD)
                val payload =
                    BufferPool.io.allocate(PAYLOAD.bytes).apply {
                        repeat(PAYLOAD) { writeByte(it.toByte()) }
                        resetForRead()
                    }
                val done = CompletableFuture<kotlin.Result<Pair<java.nio.file.Path, Long>>>()
                suspend {
                    path.prepare(client)
                    repeat(WARM_UP) { path.echo(payload) }
                    val me = Thread.currentThread().id
                    val recording = jdk.jfr.Recording()
                    recording.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace()
                    recording.start()
                    // A TOTAL, once: the bytes of one recorded run of echoes, printed beside its allocation breakdown; no gate reads it.
                    val bytes = AllocationWindows.totalOfOneRunOn(me) { repeat(BREAKDOWN_ECHOES) { path.echo(payload) } }
                    recording.stop()
                    val dump =
                        java.nio.file.Files
                            .createTempFile("breakdown", ".jfr")
                    recording.dump(dump)
                    dump to bytes
                }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                val (dump, bytes) = done.get(120, TimeUnit.SECONDS).getOrThrow()
                client.connection.close(QuicError.NoError)
                dispatcher.close()
                val rows = HashMap<String, LongArray>()
                jdk.jfr.consumer.RecordingFile
                    .readAllEvents(dump)
                    .filter { it.eventType.name == "jdk.ObjectAllocationOutsideTLAB" && it.thread?.javaName == CALLER_THREAD }
                    .forEach { e ->
                        val frames = e.stackTrace?.frames.orEmpty()
                        val site =
                            frames
                                .map { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                                .firstOrNull { !it.startsWith("Dispatched") && !it.contains("intercepted") } ?: "?"
                        val chain =
                            frames
                                .take(
                                    4,
                                ).joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                        val key = "${e.getClass("objectClass").name} | $site | $chain"
                        val row = rows.getOrPut(key) { LongArray(2) }
                        row[0]++
                        row[1] += e.getLong("allocationSize")
                    }
                java.nio.file.Files
                    .delete(dump)
                val total = rows.values.sumOf { it[1] }
                out.append(
                    "%s: counter %.1f B/echo, events %.1f B/echo over %d echoes (count and B per echo | class | made by | stack)\n".format(
                        path.label,
                        bytes.toDouble() / BREAKDOWN_ECHOES,
                        total.toDouble() / BREAKDOWN_ECHOES,
                        BREAKDOWN_ECHOES,
                    ),
                )
                rows.entries.sortedByDescending { it.value[1] }.forEach { (k, v) ->
                    out.append("  %.2f, %.1f | %s\n".format(v[0].toDouble() / BREAKDOWN_ECHOES, v[1].toDouble() / BREAKDOWN_ECHOES, k))
                }
            }
        }
        return out.toString()
    }

    /** One echo from the caller's side, on the connection's internal or public shape. */
    private sealed interface Path {
        val label: String

        suspend fun prepare(client: CoreClient)

        suspend fun echo(payload: PlatformBuffer)
    }

    private object InternalOneStream : Path {
        override val label = "internal, one stream"
        private lateinit var stream: QuicByteStream

        override suspend fun prepare(client: CoreClient) {
            stream = client.connection.openStream()
        }

        override suspend fun echo(payload: PlatformBuffer) = internalRoundTrip(stream, payload)
    }

    private object InternalNewStream : Path {
        override val label = "internal, new stream per echo"
        private lateinit var connection: CoreConnection

        override suspend fun prepare(client: CoreClient) {
            connection = client.connection
        }

        override suspend fun echo(payload: PlatformBuffer) {
            val stream = connection.openStream()
            internalRoundTrip(stream, payload)
            (stream as OwnedHalfCloseable).finishWriting()
            val end = stream.read(10.seconds)
            if (!end.isPeerFinished()) fail("the server must finish its side once ours is finished: $end")
        }
    }

    private object PublicOneStream : Path {
        override val label = "public, one stream"
        private lateinit var stream: QuicStream

        override suspend fun prepare(client: CoreClient) {
            stream =
                client.connection
                    .public()
                    .open()
                    .getOrElse { fail("not opened: $it") }
        }

        override suspend fun echo(payload: PlatformBuffer) = publicRoundTrip(stream, payload)
    }

    private object PublicNewStream : Path {
        override val label = "public, new stream per echo"
        private lateinit var connection: QuicConnection

        override suspend fun prepare(client: CoreClient) {
            connection = client.connection.public()
        }

        override suspend fun echo(payload: PlatformBuffer) {
            val stream = connection.open().getOrElse { fail("not opened: $it") }
            publicRoundTrip(stream, payload)
            stream.send.closeWrite().orReturn { fail("the finish was not written") }
            stream.receive.read { Unit }.fold({ fail("the server sent more than the echo") }, { end ->
                if (end !== End.PeerFinished) fail("the server must finish its side once ours is finished: $end")
            })
        }
    }

    private fun measure(
        path: Path,
        loopGate: Int,
        callerGate: Int,
    ) = recordedBlocking {
        withDescriptorsAbove127 {
            skipOnMissingNativeLib(PublicPathAllocationTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                    val dispatcher = CountingDispatcher(CALLER_THREAD)
                    val payload =
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            repeat(PAYLOAD) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    val done = CompletableFuture<kotlin.Result<Report>>()
                    suspend { run(client, path, payload, dispatcher) }
                        .startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val report = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    val line =
                        "[public path allocation] %s | loop %.1f B/echo | caller %.1f B/echo | resumes %.2f/echo | dispatches %.2f/echo\n%s"
                            .format(path.label, report.loop, report.caller, report.dispatches, report.dispatches, report.where)
                    println(line)
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    if (report.loop > loopGate || report.caller > callerGate) {
                        fail(
                            "%s: loop %.1f B/echo (gate %d), caller %.1f B/echo (gate %d)\n%s\nevery object:\n%s"
                                .format(path.label, report.loop, loopGate, report.caller, callerGate, report.where, breakdownOf(path)),
                        )
                    }
                }
            }
        }
    }

    /** Runs on the caller's thread: warms up, then counts each client thread's bytes and the caller's resumes per echo. */
    private suspend fun run(
        client: CoreClient,
        path: Path,
        payload: PlatformBuffer,
        dispatcher: CountingDispatcher,
    ): Report {
        path.prepare(client)
        repeat(WARM_UP) { path.echo(payload) }
        val loopId =
            Thread
                .getAllStackTraces()
                .keys
                .first { it.name == client.loop.name }
                .id
        val callerId = Thread.currentThread().id
        val recording = jdk.jfr.Recording()
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
        recording.start()
        val from = Instant.now()
        val dispatchesBefore = dispatcher.dispatches.get()
        val rounds =
            AllocationWindows.roundsOn(longArrayOf(loopId, callerId), ECHO_ROUNDS) { repeat(MEASURED / ECHO_ROUNDS) { path.echo(payload) } }
        val caller = rounds.smallest(1).toDouble() / (MEASURED / ECHO_ROUNDS)
        val loop = rounds.smallest(0).toDouble() / (MEASURED / ECHO_ROUNDS)
        val dispatches = (dispatcher.dispatches.get() - dispatchesBefore).toDouble() / MEASURED
        recording.stop()
        return Report(loop, caller, dispatches, classes(recording, from))
    }

    /** The caller's sampled allocation by class, in bytes per echo: an estimate that names the objects, never gated. */
    private fun classes(
        recording: jdk.jfr.Recording,
        from: Instant,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("public-path", ".jfr")
        recording.dump(dump)
        val byClass = HashMap<String, Long>()
        allocationSamples(dump) { it == CALLER_THREAD }
            .filter { it.startTime >= from }
            .forEach { e ->
                val frames =
                    e.stackTrace
                        ?.frames
                        .orEmpty()
                        .take(3)
                        .joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                byClass.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return byClass.entries
            .sortedByDescending { it.value }
            .take(25)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo ${it.key}" }
    }

    private class Report(
        val loop: Double,
        val caller: Double,
        val dispatches: Double,
        val where: String,
    )

    private suspend fun readOrFail(
        receive: QuicReceiveStream,
        take: Take,
    ) {
        receive.read { take.all(unguarded()) }.getOrElse { fail("the stream ended after ${take.bytes} B: $it") }
    }

    private fun measured(
        observed: Observed = Observed.No,
        body: suspend (Int) -> Unit,
    ) = recordedBlocking {
        withDescriptorsAbove127 {
            skipOnMissingNativeLib(PublicPathAllocationTests::class) {
                withCoreServer(realClock, onConnection = {
                    observed.on(it.public())
                    serveRawStreams(it)
                }) { server -> body(server.port) }
            }
        }
    }

    private suspend fun connect(
        port: Int,
        observed: Observed = Observed.No,
    ): QuicConnection {
        val client = connectCore(realClock, port, loops = loops, factory = BufferPool.io)
        gated = GatedLoop.of(loops, client.loop)
        return client.connection.public().also { observed.on(it) }
    }

    /** Whether a test's connections are observed: by an observer that keeps nothing, so only the library's cost is counted. */
    private enum class Observed(
        private val label: String,
    ) {
        No(""),
        Yes(", observed"),
        ;

        fun on(connection: QuicConnection) {
            if (this ==
                Yes
            ) {
                (connection as ObservableQuicLink).observe(
                    watch,
                    LinkNames.next("quic"),
                    (SlowStep.Over.of(100.milliseconds) as SlowStep.Over.Made.Ok).slowStep,
                )
            }
        }

        override fun toString(): String = label
    }

    /** A stream whose first read is the single byte [DOWNLOAD] gets [TOTAL] bytes back; any other is echoed until its FIN. */
    private suspend fun serveRawStreams(connection: CoreConnection) {
        val chunk = payloadOf(CHUNK)
        connection.acceptEachStream { stream ->
            when (val first = stream.read(10.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    val buffer = first
                    if (buffer.remaining() == 1 && buffer.get(buffer.position()) == DOWNLOAD) {
                        buffer.freeIfNeeded()
                        repeat((TOTAL / CHUNK).toInt()) {
                            chunk.position(0)
                            stream.writeFully(chunk, 10.seconds)
                        }
                    } else {
                        stream.writeFully(buffer, 10.seconds)
                        buffer.freeIfNeeded()
                        while (true) {
                            when (val next = stream.read(10.seconds).bufferOrNull()) {
                                is ReadBuffer -> {
                                    stream.writeFully(next, 10.seconds)
                                    next.freeIfNeeded()
                                }
                                else -> break
                            }
                        }
                    }
                }
                else -> Unit
            }
            stream.close()
        }
    }

    private class Row(
        val caller: Double,
        val loop: Double,
        val rounds: LoopRounds,
    ) {
        fun gate(
            callerGate: Double,
            loopGate: Double,
        ) = assertTrue(
            caller <= callerGate && loop <= stackLoopGate(loopGate),
            "caller %.1f B/op (gate %.0f), loop %.1f (gate %.0f)".format(caller, callerGate, loop, stackLoopGate(loopGate)) +
                rounds.evidence(),
        )
    }

    /**
     * The client's loop's and the caller's smallest round of [rounds], in bytes per operation: [round] does one round and answers
     * how many operations it held. A cost per operation is in every round; a one-off charged to a thread inside one (a flight ring
     * doubling, the first stall report's class loading, a JIT request's strings) is in one.
     */
    private inline fun rowOf(
        callerThread: Long,
        rounds: Int,
        round: (Int) -> Long,
    ): Row {
        val measured = gated.measured(longArrayOf(callerThread), rounds, round)
        return Row(measured.beside(0..0), measured.loop(), measured)
    }

    private fun report(
        what: String,
        row: Row,
    ) = println("[public path allocation] %s: caller %.1f B/op, loop %.1f B/op".format(what, row.caller, row.loop))

    private companion object {
        const val CALLER_THREAD = "public-path-caller"
        const val DOWNLOAD: Byte = 'D'.code.toByte()
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val ECHO_ROUNDS = 4
        const val BREAKDOWN_ECHOES = 500
        const val ECHO = 64
        const val CHUNK = 1024
        const val TOTAL = 16L * 1_048_576
        const val WARM_BYTES = 2L * 1_048_576
        const val ECHO_WARM_UP = 2_000
        const val ECHOES = 5_000
        const val FOREIGN_ROUNDS = 4
        const val FOREIGN_ECHOES = 250
        const val NEW_WARM_UP = 500
        const val NEW_STREAMS = 2_000

        // The public path against the internal one, a little over what JDK 25 on macOS measures: per echo on one stream
        // 369 B on the caller (internal 632), 1 resume, 0 on the loop; per new-stream echo 2,080 B (internal 2,169),
        // 4 resumes, 0 B on the loop. A read parks as the read's own `ReadHold.Waiting`, which watches the caller's job
        // by one handle, so a wait makes no cancellable continuation and no frame of its own; a write copies into the stream's
        // send queue and allocates nothing. A new stream adds the boxed `StreamOpen`, the `CoreBidiStream`, its two
        // direction wrappers and their state cells, the send queue and the read inbox, and its `finish`'s wait, which parks as the sender's own
        // `Waiting` with its deadline armed on the loop (no timeout coroutine).
        const val LOOP_GATE = 8
        const val LOOP_GATE_NEW = 44
        const val JDK_LOOP_GATE_ONE = 130
        const val JDK_LOOP_GATE_NEW = 260
        const val PUBLIC_CALLER_GATE_ONE = 410
        const val PUBLIC_CALLER_GATE_NEW = 2_790

        // Per op on the caller, the same shapes a little over what JDK 25 on macOS measures: an echo 369 B, 0 on the loop; a new
        // stream per echo 2,610-2,710 B and 15-16 B on the loop (the buffer pool's node for the released send buffer, and
        // kotlinx's `Removed` marker when the loop wakes a writeAndFinish that parked); a download read 272 B.
        const val ECHO_CALLER_GATE = 410.0
        const val ECHO_LOOP_GATE = 8.0
        const val NEW_CALLER_GATE = 2_170.0
        const val NEW_LOOP_GATE = 44.0

        // The keeping read: two reads per echo, the second lent what the first left, 504 B on the caller and 0 on the loop; a
        // new stream read to its end with keeping reads costs what the dropping reads do.
        const val KEEPING_ECHO_CALLER_GATE = 535.0
        const val KEEPING_NEW_CALLER_GATE = 2_190.0
        const val DOWNLOAD_CALLER_GATE = 290.0
        const val DOWNLOAD_LOOP_GATE = 8.0
        const val DOWNLOAD_ROUNDS = 7

        fun payloadOf(size: Int) =
            BufferPool.io.allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }

        fun byteOf(value: Byte) =
            BufferPool.io.allocate(1.bytes).apply {
                writeByte(value)
                resetForRead()
            }
    }
}

private suspend fun internalRoundTrip(
    stream: QuicByteStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    stream.writeAvailable(payload, 10.seconds)
    var received = 0
    while (received < payload.limit()) {
        val result = stream.read(10.seconds)
        val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
        received += resultBytes.remaining()
        resultBytes.freeIfNeeded()
    }
}

private suspend fun publicRoundTrip(
    stream: QuicStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    stream.send.write(payload).orReturn { fail("the echo's write was not written: $it") }
    var received = 0
    while (received < payload.limit()) {
        received += stream.receive.read { remaining.also { skip() } }.getOrElse { fail("the echo ended early: $it") }
    }
}

/** [native] on the native stack; on the JDK stack (Windows) it also allows the selector's boxed handles. */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
private val watch = TransportConfig.Default.observe(AllLayers.Info, Observer { }).watch as Watch.On

private fun stackLoopGate(native: Double): Double = loopGateOfThisStack(native, native + JDK_BOXED_HANDLES_PER_OP)

/** Sends [bytes] from their start, wherever the last send left them; whether they were all taken. */
private suspend inline fun QuicSendStream.unmoved(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
): Boolean {
    bytes.position(0)
    return write(bytes, end).fold({ true }, { false })
}
