package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The options of the scenario tests drawn from other libraries' suites: a 30 s idle timeout and no path-size probing. */
internal val scenarioOptions: QuicOptions =
    QuicOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withCertificateCheck(CertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
        .withPmtuDiscovery(PmtuDiscovery.Off)

/** What a move's new socket is asked to bind to: its own address, a port it picks. */
internal val SCENARIO_ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)

/** The client's loop is asked to move now, to a network no earlier move of this pair named. */
internal fun VirtualPair.moveNow() = client.parts.migrate(SCENARIO_ANY, RttPrior.CONFIGURED, freshNetwork())

/** The server accepts the connection (the deferred answers with it) and echoes every stream the client opens, byte for byte, until it ends. */
internal fun CoroutineScope.serveEchoes(pair: VirtualPair): CompletableDeferred<CoreConnection> {
    val accepted = CompletableDeferred<CoreConnection>()
    launch {
        // swallowed-cause-ok: the connection ends the accept by an exception when the pair stops; what the test asserts is the echo
        runCatching {
            val server = pair.accept()
            accepted.complete(server)
            while (true) {
                val stream = server.acceptStream()
                launch {
                    // swallowed-cause-ok: the connection ends the stream by an exception when the pair stops; what the test asserts is the echo
                    runCatching {
                        while (true) {
                            when (val read = stream.read(2.seconds).bufferOrNull()) {
                                is ReadBuffer ->
                                    try {
                                        stream.writeAvailable(read, 1.seconds)
                                    } finally {
                                        read.freeIfNeeded()
                                    }
                                else -> break
                            }
                        }
                        (stream as OwnedHalfCloseable).finishWriting()
                    }
                }
            }
        }
    }
    return accepted
}

/** A buffer of [size] bytes, ready to read. */
internal fun scenarioPayload(size: Int): PlatformBuffer =
    BufferPool.io.allocate(size.bytes).apply {
        repeat(size) { writeByte(it.toByte()) }
        resetForRead()
    }

/** One request of [size] bytes on a new stream, and how many bytes of its echo came back before the stream ended. */
internal suspend fun VirtualPair.requestOnce(
    size: Int,
    readWithin: kotlin.time.Duration = 2.seconds,
): Int {
    val stream = client.connection.openStream()
    stream.writeAvailableAndFree(scenarioPayload(size), 1.seconds)
    (stream as OwnedHalfCloseable).finishWriting()
    var got = 0
    while (true) {
        when (val read = stream.read(readWithin).bufferOrNull()) {
            is ReadBuffer -> {
                got += read.remaining()
                read.freeIfNeeded()
            }
            else -> return got
        }
    }
}

/** The phases of the path steps the client's flight recorded, in order; the dump is loop work, so the pair runs until it is taken. */
internal suspend fun VirtualPair.pathPhases(): List<String> {
    val recorded = ArrayList<TraceEvent>()
    var dumped = false
    kotlinx.coroutines.coroutineScope {
        launch {
            client.connection.dumpFlight(TraceSink { recorded += it })
            dumped = true
        }
        runUntil { dumped }
    }
    return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
}

/** The same, taken in the middle of a [VirtualPair.runUntil]: another coroutine of the test drives the pair meanwhile. */
internal suspend fun VirtualPair.pathPhasesNow(): List<String> {
    val recorded = ArrayList<TraceEvent>()
    client.connection.dumpFlight(TraceSink { recorded += it })
    return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
}

/** How many moves of the client landed, kept up to date by a coroutine of the test for as long as it runs. */
internal class LandedMoves(
    private val scope: CoroutineScope,
    private val pair: VirtualPair,
) {
    var count = 0
        private set

    /** The path steps of the last look, in order. */
    var phases: List<String> = emptyList()
        private set

    private val watching =
        scope.launch {
            while (true) {
                phases = pair.pathPhasesNow()
                count = phases.count { it == "Migrated" }
            }
        }

    fun stop() = watching.cancel()
}

/** Virtual milliseconds of [nanos]. */
internal fun millis(nanos: Long): Long = nanos / 1_000_000L

/** At no moment had the server sent [address] more than three times what had come from it (RFC 9000 section 8.1); sending it nothing is fine. */
internal fun VirtualPair.assertWithinThreeTimes(address: PathKey) {
    var total = 0L
    for (hop in repliedTo.filter { it.address == address }) {
        total += hop.size
        val came = receivedAtServer.filter { it.address == address && it.at <= hop.at }.sumOf { it.size }
        kotlin.test.assertTrue(total <= 3L * came, "sent $total bytes to an address $came bytes had come from, at ${hop.at}")
    }
}

/** Runs until [moves] landed [count] moves, or fails naming what the client's path steps and spare ids were. */
internal suspend fun VirtualPair.landing(
    moves: LandedMoves,
    count: Int,
    within: kotlin.time.Duration,
) {
    try {
        runUntil(within = within) { moves.count >= count }
    } catch (late: IllegalStateException) {
        throw AssertionError(
            "move $count did not land in $within: steps ${moves.phases}, spare ids ${clientSpareIds()}, " +
                "paths ${clientPaths().map { "active=${it.active} sent=${it.sent} recv=${it.recv} lost=${it.lost} cwnd=${it.cwnd}" }}",
            late,
        )
    }
}

/** Runs until the client's next move lands (its second socket is promoted), or fails after [within] naming where the move stood. */
internal suspend fun VirtualPair.landNextMove(within: kotlin.time.Duration) {
    val before = promotedAt
    try {
        runUntil(within = within) { promotedAt > before }
    } catch (late: IllegalStateException) {
        throw AssertionError(
            "no move landed in $within: second sockets asked $opensAsked, sockets $clientSockets, spare ids ${clientSpareIds()}, " +
                "paths ${clientPaths().map { "active=${it.active} sent=${it.sent} recv=${it.recv} lost=${it.lost}" }}",
            late,
        )
    }
}

/** The pair runs [length] in steps of a millisecond: what is still in flight arrives and settles, each step within its own pass allowance. */
internal suspend fun VirtualPair.settleFor(length: kotlin.time.Duration) {
    repeat(length.inWholeMilliseconds.toInt()) { runFor(1.milliseconds) }
}
