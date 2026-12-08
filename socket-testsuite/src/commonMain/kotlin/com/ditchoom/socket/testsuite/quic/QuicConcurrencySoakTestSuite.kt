package com.ditchoom.socket.testsuite.quic

import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.describe
import com.ditchoom.socket.quic.fold
import com.ditchoom.socket.quic.read
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicIntArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Shared **concurrency + soak** test suite. Drives many concurrent streams, many concurrent connections, and a
 * sustained sequential echo loop, asserting the connection does not hang, does not fail a block with an escaped
 * engine exception, and delivers every byte exactly as sent. Each platform supplies a [testTlsConfig]; the test bodies
 * are inherited.
 *
 * A read lends the connection's own buffer for the length of its block, so no caller holds a read buffer past its
 * block and none can leak one; the connection's own memory is pinned by the core's allocation gates.
 *
 * **Determinism.** Fixed, bounded workloads (exact stream/connection/round counts) with exact-content assertions — not
 * probabilistic flake-catchers.
 *
 * ## No per-test escape hatch
 * No hook lets a member return early from a test: an early return is reported as a **pass** — silently on Kotlin/Native,
 * where there is no `assume`. A platform that genuinely cannot open concurrent connections to one endpoint must override
 * [wrapTestBody] and call `recordSkip(TheMember::class, reason, gate)` without invoking the block, which emits the
 * `[TEST-SKIPPED]` marker the CI skip inventory counts.
 */
abstract class QuicConcurrencySoakTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform hook for skip-on-missing-native-lib (JVM converts `UnsatisfiedLinkError` to a skip). */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            verifyPeer = false,
            // Scaled so it stays above the (also-scaled) runQuicTest cap on a loaded runner — a soak run that
            // legitimately takes longer under load must not trip an idle timeout mid-transfer.
            idleTimeout = IdleTimeout.After(30.seconds.scaled),
            incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(HIGH_CONCURRENT_STREAMS.toUInt())),
        ).withTraceRing("soak")

    // ---- tests -------------------------------------------------------------------------------------

    /** Open [CONCURRENT_STREAMS] streams at once on one connection; assert every one round-trips. */
    @Test
    fun manyConcurrentStreamsOnOneConnectionRoundTrip() =
        runQuicTest {
            wrapTestBody { concurrentStreams(CONCURRENT_STREAMS, "stream", 15) }
        }

    /**
     * Higher-concurrency stream-mux stress: [HIGH_CONCURRENT_STREAMS] streams opened at once on ONE connection (~3x
     * [CONCURRENT_STREAMS]), to push per-stream bookkeeping and the `initial_max_streams` credit flow harder. A loaded
     * runner is given proportionally more wall-clock via `.scaled`, never a weaker assertion.
     */
    @Test
    fun manyConcurrentStreamsHighConcurrencyRoundTrip() =
        runQuicTest(timeout = 25.seconds) {
            wrapTestBody {
                withDiffDebug("manyConcurrentStreamsHighConcurrency", { "scale=${testTimeScale()} streams=$HIGH_CONCURRENT_STREAMS" }) {
                    concurrentStreams(HIGH_CONCURRENT_STREAMS, "hi-stream", 20)
                }
            }
        }

    /** Opens [count] streams at once on one connection, each echoing `"$prefix-$i"`, and asserts every one round-trips. */
    private suspend fun concurrentStreams(
        count: Int,
        prefix: String,
        timeoutSeconds: Int,
    ) = withEchoListener { port ->
        val results =
            withConnection("127.0.0.1", port, options, timeout = timeoutSeconds.seconds.scaled) { connection ->
                coroutineScope {
                    (0 until count)
                        .map { i -> async { connection.openStream { it.echoExact("$prefix-$i") }.orFail() } }
                        .awaitAll()
                }
            }
        results.forEachIndexed { i, echoed -> assertEquals("$prefix-$i", echoed, "stream $i did not round-trip under concurrency") }
    }

    /** Open [CONCURRENT_CONNECTIONS] connections at once, one echo each; assert every one round-trips. */
    @Test
    fun manyConnectionsConcurrentlyRoundTrip() =
        runQuicTest {
            wrapTestBody {
                withEchoListener { port ->
                    val results =
                        coroutineScope {
                            (0 until CONCURRENT_CONNECTIONS)
                                .map { i ->
                                    async {
                                        withConnection("127.0.0.1", port, options, timeout = 15.seconds.scaled) { connection ->
                                            connection.openStream { it.echoExact("conn-$i") }.orFail()
                                        }
                                    }
                                }.awaitAll()
                        }
                    results.forEachIndexed {
                        i,
                        echoed,
                        ->
                        assertEquals("conn-$i", echoed, "connection $i did not round-trip under concurrency")
                    }
                }
            }
        }

    /**
     * Higher-concurrency connection stress: [HIGH_CONCURRENT_CONNECTIONS] independent connections opened at once (~3x
     * [CONCURRENT_CONNECTIONS]), each round-tripping one echo: simultaneous handshakes and per-connection setup/teardown
     * under heavier load than the baseline.
     */
    @Test
    fun manyConnectionsHighConcurrencyRoundTrip() =
        runQuicTest(timeout = 30.seconds) {
            wrapTestBody {
                val progress = ConnectionProgress(HIGH_CONCURRENT_CONNECTIONS)
                withDiffDebug(
                    "manyConnectionsHighConcurrency",
                    { "scale=${testTimeScale()} connections=$HIGH_CONCURRENT_CONNECTIONS ${progress.describe()}" },
                ) {
                    withListener(testTlsConfig(), options) { listener ->
                        val serving =
                            launch {
                                listener.handleConnections { connection ->
                                    progress.serverAccepted()
                                    connection.handleStreams { incoming ->
                                        progress.serverStream()
                                        echoStream(incoming)
                                        progress.serverEchoed()
                                    }
                                }
                            }
                        try {
                            val results =
                                coroutineScope {
                                    (0 until HIGH_CONCURRENT_CONNECTIONS)
                                        .map { i ->
                                            async {
                                                progress.enter(i, ConnectionProgress.CONNECTING)
                                                withConnection(
                                                    "127.0.0.1",
                                                    listener.port,
                                                    options,
                                                    timeout = 25.seconds.scaled,
                                                ) { connection ->
                                                    progress.enter(i, ConnectionProgress.OPENING_STREAM)
                                                    val echoed =
                                                        connection
                                                            .openStream {
                                                                it.echoExact(
                                                                    "hi-conn-$i",
                                                                ) { phase -> progress.enter(i, phase) }
                                                            }.orFail()
                                                    progress.enter(i, ConnectionProgress.DONE)
                                                    echoed
                                                }
                                            }
                                        }.awaitAll()
                                }
                            results.forEachIndexed { i, echoed ->
                                assertEquals("hi-conn-$i", echoed, "connection $i did not round-trip at high concurrency")
                            }
                        } finally {
                            serving.cancel()
                        }
                    }
                }
            }
        }

    /** Sustained sequential echo over one stream for [SOAK_ROUNDS] rounds, each round's bytes exactly as sent. */
    @Test
    fun sustainedEchoLoopHasNoPerOperationLeak() =
        runQuicTest {
            wrapTestBody {
                withEchoListener { port ->
                    withConnection("127.0.0.1", port, options, timeout = 15.seconds.scaled) { connection ->
                        connection
                            .openStream { stream ->
                                for (round in 0 until SOAK_ROUNDS) {
                                    assertEquals("round-$round", stream.echoExact("round-$round"), "soak round $round did not round-trip")
                                }
                            }.orFail()
                    }
                }
            }
        }

    // ---- helpers -----------------------------------------------------------------------------------

    /** A listener echoing every stream of every connection, for the length of [block], which gets its port. */
    private suspend fun withEchoListener(block: suspend (port: Int) -> Unit) =
        withListener(testTlsConfig(), options) { listener ->
            val serving = launch { listener.handleConnections { it.handleStreams(::echoStream) } }
            try {
                block(listener.port)
            } finally {
                serving.cancel()
            }
        }

    /** Writes [payload] and reads exactly its length back, answering what came back. */
    private suspend fun QuicStream.echoExact(
        payload: String,
        phase: (Int) -> Unit = {},
    ): String {
        phase(ConnectionProgress.WRITING)
        assertIs<StreamWrite.Written>(send.writeText(payload, policy = WritePolicy.Bounded(10.seconds.scaled)))
        phase(ConnectionProgress.AWAITING_ECHO)
        return receive.readExactBytes(payload.length, ReadPolicy.Bounded(10.seconds.scaled), payload)
    }

    /**
     * Reads [total] bytes, then decodes — deliberately in that order: decoding each chunk as it arrived died inside
     * `readString` with a bare `MalformedInputException` when the echoed bytes were not what was sent, discarding the
     * evidence. Capturing the raw bytes first makes a corruption self-diagnosing.
     */
    private suspend fun QuicReceiveStream.readExactBytes(
        total: Int,
        policy: ReadPolicy,
        expected: String,
    ): String {
        val received = ArrayList<Byte>(total)
        var chunks = 0
        while (received.size < total) {
            val more =
                seam
                    .read(policy) { chunk ->
                        chunks++
                        repeat(chunk.remaining()) { received.add(chunk.readByte()) }
                    }.fold({ true }, { false })
            if (!more) break
        }
        val bytes = received.toByteArray()
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            throw AssertionError(describeCorruption(expected, bytes, chunks), e)
        }
    }

    /** What the echo returned instead of the bytes sent, kept as evidence rather than a bare decode failure. */
    private fun describeCorruption(
        expected: String,
        received: ByteArray,
        chunks: Int,
    ): String {
        val expectedBytes = expected.encodeToByteArray()
        val divergence =
            received.indices.firstOrNull { i ->
                i >= expectedBytes.size || received[i] != expectedBytes[i]
            } ?: -1
        return listOf(
            "echoed bytes are not valid UTF-8 — the peer returned bytes that were never sent.",
            "  expected : \"$expected\" (${expectedBytes.size} bytes)",
            "  expected : ${expectedBytes.toHex()}",
            "  received : ${received.toHex()} (${received.size} bytes)",
            "  printable: ${received.toPrintable()}",
            "  chunks   : $chunks read(s); first divergence at index $divergence",
        ).joinToString("\n")
    }

    private fun ByteArray.toHex(): String =
        joinToString(" ") { b ->
            val v = b.toInt() and 0xFF
            "${HEX[v shr 4]}${HEX[v and 0xF]}"
        }

    private fun ByteArray.toPrintable(): String {
        val sb = StringBuilder(size)
        for (b in this) {
            sb.append(if (b >= 0x20 && b < 0x7F) b.toInt().toChar() else '.')
        }
        return sb.toString()
    }

    /**
     * Where each client of the high-concurrency connection test is, and what the server has done, kept so a
     * timeout names the stuck phase instead of only "Timed out waiting for 30000 ms" (a per-op 10 s budget
     * at scale 3, not the test's own deadline). Read only when the test fails; written from any thread.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private class ConnectionProgress(
        count: Int,
    ) {
        private val phases = AtomicIntArray(count)
        private val accepted = AtomicInt(0)
        private val streams = AtomicInt(0)
        private val echoes = AtomicInt(0)

        fun enter(
            connection: Int,
            phase: Int,
        ) = phases.storeAt(connection, phase)

        fun serverAccepted() = accepted.incrementAndFetch()

        fun serverStream() = streams.incrementAndFetch()

        fun serverEchoed() = echoes.incrementAndFetch()

        fun describe(): String {
            val byPhase = (0 until phases.size).groupBy { phases.loadAt(it) }
            val clients =
                byPhase.entries
                    .sortedBy { it.key }
                    .joinToString(" ") { (phase, who) -> "${NAMES[phase]}=${who.size}$who" }
            return "clients[$clients] server[accepted=${accepted.load()} streams=${streams.load()} " +
                "echoes=${echoes.load()}]"
        }

        companion object {
            const val CONNECTING = 1
            const val OPENING_STREAM = 2
            const val WRITING = 3
            const val AWAITING_ECHO = 4
            const val DONE = 5
            private val NAMES = listOf("not-started", "connecting", "opening-stream", "writing", "awaiting-echo", "done")
        }
    }

    private companion object {
        private const val HEX = "0123456789abcdef"

        private const val CONCURRENT_STREAMS = 20
        private const val CONCURRENT_CONNECTIONS = 8

        // Higher-concurrency variants (~3x the baseline). Bounded so they stay CI-safe under the
        // (scaled) runQuicTest caps on a loaded loopback runner; only the timeouts scale, not the counts.
        private const val HIGH_CONCURRENT_STREAMS = 64
        private const val HIGH_CONCURRENT_CONNECTIONS = 24

        /** Sequential round trips on one stream: enough that any per-round wedge or corruption shows. */
        private const val SOAK_ROUNDS = 128
    }
}
