package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.SizedEncoder
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.readKeeping
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a WebTransport session's stream allocates on the caller's thread, on a real connection, beside the core's own
 * stream on the same connection, in interleaved rounds. A value tried after the first (which carries the stream's
 * header) is encoded straight into the core's open chunk and allocates nothing; a suspending send and a frame received
 * cost what the core's do, plus at most the stream's own pinned share. A try-send's smallest round is compared (a C2
 * compile request can charge string resolution to the thread in one round, never in all); a send's and a receive's
 * middle round beside the core's, as a one-off lands on either side, above or below (a core round once took 144 B less).
 */
class WebTransportStreamAllocationTest {
    @Test
    fun aValueTriedOnASessionStreamAllocatesNothing() =
        session { core, quic ->
            val send = (core.streams.openUni() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(send.write(Tick, TickCodec) === WebTransportWrite.Written)
            var sent = 0
            val rounds =
                AllocationWindows.phasesOn(Thread.currentThread().id, ROUNDS, 1, warm = WARM_UP) { round ->
                    round.measure(0) { repeat(SENDS) { if (send.trySend(Tick, TickCodec) === WebTransportSend.Queued) sent++ } }
                    delay(DRAIN)
                }
            println("[webtransport stream try-send allocation] $SENDS per round: ${rounds.all(0).joinToString()} B")
            assertTrue(sent > SENDS, "only $sent values were taken")
            assertEquals(0L, rounds.smallest(0), "try-send rounds ${rounds.all(0).joinToString()} B")
        }

    @Test
    fun aValueSentOnASessionStreamAllocatesTheCoresSendAndNoMore() =
        session { core, quic ->
            val send = (core.streams.openUni() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(send.write(Tick, TickCodec) === WebTransportWrite.Written)
            val raw = quic.openUni().getOrElse { fail("no stream was opened: $it") }
            // Phase 0 is ours, 1 the core's, in interleaved rounds.
            val rounds =
                AllocationWindows.phasesOn(Thread.currentThread().id, ROUNDS, 2, warm = WARM_UP) { round ->
                    round.measure(1) { repeat(SENDS) { check(raw.seam.writeValue(Tick, TickCodec) === StreamWrite.Written) } }
                    delay(DRAIN)
                    round.measure(0) { repeat(SENDS) { check(send.write(Tick, TickCodec) === WebTransportWrite.Written) } }
                    delay(DRAIN)
                }
            compare("send", SENDS, ArrayList(rounds.all(0)), ArrayList(rounds.all(1)), SENT_EXTRA_MAX_BYTES)
        }

    @Test
    fun aFrameReceivedOnASessionStreamAllocatesTheCoresReceiveAndNoMore() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            // Each stream's first value (ours with the header) has the peer answer with every frame of the test.
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val (rawSend, raw) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            var got = 0L
            // Phase 0 is ours, 1 the core's, in interleaved rounds.
            lateinit var rounds: AllocationWindows.Phases
            notKept {
                rounds =
                    AllocationWindows.phasesOn(Thread.currentThread().id, ROUNDS, 2, warm = WARM_UP) { round ->
                        round.measure(1) {
                            repeat(
                                RECEIVES,
                            ) {
                                raw.seam
                                    .read(
                                        TickCodec,
                                        TickCodec,
                                        MAX_FRAME.bytes,
                                    ) { got += it as Int }
                                    .fold({ }, { fail("no frame: $it") })
                            }
                        }
                        // One decode of each of ours is held past the 20 us, as a paused thread holds it: it costs the stream nothing.
                        TickCodec.holdNext.set(true)
                        round.measure(0) {
                            repeat(RECEIVES) {
                                stream.receive
                                    .read(TickCodec, TickCodec, MAX_FRAME.bytes) { got += it as Int }
                                    .fold({ }, { fail("no frame: $it") })
                            }
                        }
                    }
            }
            assertEquals(2L * (WARM_UP + ROUNDS) * RECEIVES * TickCodec.SIZE, got)
            compare("receive", RECEIVES, ArrayList(rounds.all(0)), ArrayList(rounds.all(1)), RECEIVED_EXTRA_MAX_BYTES)
        }

    // A read lends the stream's bytes guarded (the lease is a number, the block's receiver inlined): a read that finds its bytes costs
    // what the core's read does and no more. Not nothing: the read itself (its wait cell, the core's frames) allocates, 208 B on the
    // core. What a read allocates is measured only where it finds its bytes held, so each is first waited for, unmeasured, with a
    // keeping read whose block takes none (the bytes stay): a read that parks costs a continuation more, and whether one parks is
    // the peer's arrival, not the stream's. A read lends everything held, so the warm-up is a number of reads (the first ones,
    // still in the interpreter, allocate 1.5 to 2.4 KB each) and the peer sends without end.
    @Test
    fun aReadOnASessionStreamAllocatesTheCoresReadAndNoMore() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val (rawSend, raw) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            val held = ReadAtLeast.Any
            repeat(READ_WARM_UP) {
                raw.seam.readKeeping(atLeast = held) { }.fold({ }, { fail("no bytes held: $it") })
                raw.read { skip() }.fold({ }, { fail("no bytes: $it") })
                stream.receive.quic
                    .readKeeping(atLeast = held) { }
                    .fold({ }, { fail("no bytes held: $it") })
                stream.receive.read { skip() }.fold({ }, { fail("no bytes: $it") })
            }
            // A round that ran while the JIT compiled or installed code is not counted (a compile requested on this thread charges its
            // method's names to the thread: 112 B, 120 B, 288 B seen), and one that never settles throws: no round is dropped for its size.
            val rounds =
                settledRounds(ROUNDS) {
                    AllocationWindows.roundOn(phases = 2) { round ->
                        raw.seam.readKeeping(atLeast = held) { }.fold({ }, { fail("no bytes held: $it") })
                        round.measure(1) { raw.read { skip() }.fold({ }, { fail("no bytes: $it") }) }
                        stream.receive.quic
                            .readKeeping(atLeast = held) { }
                            .fold({ }, { fail("no bytes held: $it") })
                        round.measure(0) { stream.receive.read { skip() }.fold({ }, { fail("no bytes: $it") }) }
                    }
                }
            // Phase 0 is ours, 1 the core's.
            val ours = AllocationWindows.all(rounds, 0)
            val cores = AllocationWindows.all(rounds, 1)
            println(
                "[webtransport stream read allocation] $ROUNDS reads of held bytes: ours ${ours.joinToString()} B; " +
                    "the core's ${cores.joinToString()} B",
            )
            val extra = ours.max() - cores.max()
            assertTrue(extra <= READ_EXTRA_MAX_BYTES, "a read adds $extra B over the core's, more than $READ_EXTRA_MAX_BYTES")
        }

    // A client connection with one admitted session over it; the server reads every stream to its end and answers a
    // bidirectional one with the frames a receive test takes.
    private fun session(block: suspend (WebTransportSessionCore, QuicConnection) -> Unit) =
        recordedBlocking {
            withTimeout(60.seconds) {
                val options =
                    QuicOptions.Default
                        .withPeerVerification(
                            PeerVerification.Skipped,
                        ).withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                connectionScope {
                    val listener =
                        bindQuic(
                            Quiche,
                            BindTo.loopback(LocalPort.Ephemeral),
                            Alpn("w2"),
                            tlsConfig(),
                            options,
                        ).getOrElse { fail("not serving: $it") }
                    val done = CompletableDeferred<Unit>()
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                connection.handleStreams { peer(this) }
                                done.await()
                            }
                        }
                    try {
                        connectQuic(Quiche, Dial("127.0.0.1", listener.port), Alpn("w2"), options) {
                            val connection = this
                            val link = QuicLink(connection, TransportConfig.Default)
                            val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
                            val core = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session.also { it.opened() }
                            block(core, connection)
                        }.getOrElse { fail("not connected: $it") }
                    } finally {
                        done.complete(Unit)
                        serving.cancel()
                    }
                }
            }
        }

    private suspend fun peer(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicReceiveStream -> incoming.seam.readEach { it.position(it.limit()) }
            is QuicStream -> {
                incoming.receive.seam.readEach { it.position(it.limit()) }
                // Until the connection ends: a read test runs as many rounds as the JIT leaves unsettled, and each lends up to 64 KiB.
                // The stream's flow control holds the peer back while nobody reads. Its writes have no deadline: the default 15 s one would
                // end this stream (reset, code 0) under a reader that paused that long, and this test measures allocations, not deadlines.
                var written = true
                while (written) {
                    written =
                        incoming.send.seam.writeValue(Tick, TickCodec, SendEnd.More, Deadline.UntilClosed) === StreamWrite.Written
                }
            }
        }
    }

    // The session stream's rounds beside the core's: its middle round may exceed theirs by [extraMaxBytes] and no more.
    private fun compare(
        what: String,
        perRound: Int,
        ours: List<Long>,
        cores: List<Long>,
        extraMaxBytes: Long,
    ) {
        val extra = ours.sorted()[ours.size / 2] - cores.sorted()[cores.size / 2]
        println(
            "[webtransport stream $what allocation] $perRound per round, ours ${ours.joinToString()} B; " +
                "the core's ${cores.joinToString()} B; ours adds ${extra.toDouble() / perRound} B each",
        )
        assertTrue(extra <= extraMaxBytes, "$what: ours adds $extra B a round of $perRound over the core's, more than $extraMaxBytes")
    }

    // Runs [measured] as an application does, with no flight evidence kept. While it is, a decode over 20 us (the machine paused the
    // thread) leaves a note, 384 B on the thread that decoded: the test's record, not the stream's cost. What was kept is kept again.
    private inline fun notKept(measured: () -> Unit) {
        val before = FlightEvidence.release()
        try {
            measured()
        } finally {
            FlightEvidence.keep()
            before.forEach(FlightEvidence::add)
        }
    }

    // Of the test's one thread: reading it allocates nothing.
    private fun tlsConfig(): QuicTlsConfig {
        fun path(name: String) =
            java.io
                .File((this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")).toURI())
                .absolutePath
        return QuicTlsConfig.of(path("cert.crt"), path("cert.key"))
    }

    /** The one value sent, so no send allocates one. */
    private object Tick

    /** A one-byte length, then [SIZE] - 1 bytes, its size stated as an Int; it decodes to its size, a cached boxed Int. */
    private object TickCodec : Codec<Any>, SizedEncoder<Any>, FrameDetector {
        override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize = WireSize.exact(encodedBytes(value, context).bytes)

        const val SIZE = 16
        private const val HELD_NANOS = 60_000L

        /** The next decode takes [HELD_NANOS]. */
        val holdNext = AtomicBoolean()

        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            buffer.writeByte((SIZE - 1).toByte())
            repeat(SIZE - 1) { buffer.writeByte(it.toByte()) }
        }

        override fun encodedBytes(
            value: Any,
            context: EncodeContext,
        ): Int = SIZE

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Any {
            if (holdNext.compareAndSet(true, false)) {
                val until = System.nanoTime() + HELD_NANOS
                while (System.nanoTime() < until) Thread.onSpinWait()
            }
            val length = buffer.readByte().toInt()
            buffer.position(buffer.position() + length)
            return 1 + length
        }

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            if (stream.available() < baseOffset + 1) {
                FrameSize.NeedsMoreData
            } else {
                FrameSize.declared(0, (1 + stream.peekByte(baseOffset).toInt()).toLong())
            }
    }

    private companion object {
        const val WARM_UP = 3
        const val ROUNDS = 16
        const val SENDS = 64
        const val RECEIVES = 2_000
        const val MAX_FRAME = 64

        // A read of the read test lends all the stream holds, up to 64 KiB; the peer sends until the connection ends (see `peer`).
        const val READ_WARM_UP = 24
        val DRAIN = 20.milliseconds

        // Measured on a Mac (JVM 21, `http3AllocationTest`): the stream adds 0 B to the core's 128 B send and 408 B
        // receive (a 16-byte frame, its waits included). Its own suspend frame was 80 B a send and 56 B a receive before both were inlined.
        const val SENT_EXTRA_MAX_BYTES = 0L
        const val RECEIVED_EXTRA_MAX_BYTES = 0L

        // What a read of held bytes adds to the core's own: nothing. The stream's frame is inlined into `read`, and the core seam's own frame
        // (`CoreReadSeam.inboxRead`) spills what it needs after the park, as the core's read does.
        const val READ_EXTRA_MAX_BYTES = 0L
    }
}
