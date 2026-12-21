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
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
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
                (1..WARM_UP + ROUNDS).map {
                    val before = allocated()
                    repeat(SENDS) { if (send.trySend(Tick, TickCodec) === WebTransportSend.Queued) sent++ }
                    val after = allocated()
                    delay(DRAIN)
                    after - before
                }
            assertTrue(sent > SENDS, "only $sent values were taken")
            val smallest = rounds.drop(WARM_UP).min()
            println("[webtransport stream try-send allocation] $SENDS per round: ${rounds.drop(WARM_UP).joinToString()} B")
            assertEquals(0L, smallest, "try-send rounds ${rounds.joinToString()} B")
        }

    @Test
    fun aValueSentOnASessionStreamAllocatesTheCoresSendAndNoMore() =
        session { core, quic ->
            val send = (core.streams.openUni() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(send.write(Tick, TickCodec) === WebTransportWrite.Written)
            val raw = quic.openUni().getOrElse { fail("no stream was opened: $it") }
            val ours = ArrayList<Long>()
            val cores = ArrayList<Long>()
            repeat(WARM_UP + ROUNDS) { round ->
                var before = allocated()
                repeat(SENDS) { check(raw.seam.writeValue(Tick, TickCodec) === StreamWrite.Written) }
                if (round >= WARM_UP) cores += allocated() - before
                delay(DRAIN)
                before = allocated()
                repeat(SENDS) { check(send.write(Tick, TickCodec) === WebTransportWrite.Written) }
                if (round >= WARM_UP) ours += allocated() - before
                delay(DRAIN)
            }
            compare("send", SENDS, ours, cores, SENT_EXTRA_MAX_BYTES)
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
            val ours = ArrayList<Long>()
            val cores = ArrayList<Long>()
            repeat(WARM_UP + ROUNDS) { round ->
                var before = allocated()
                repeat(
                    RECEIVES,
                ) { raw.seam.read(TickCodec, TickCodec, MAX_FRAME.bytes) { got += it as Int }.fold({ }, { fail("no frame: $it") }) }
                if (round >= WARM_UP) cores += allocated() - before
                before = allocated()
                repeat(RECEIVES) {
                    stream.receive.read(TickCodec, TickCodec, MAX_FRAME.bytes) { got += it as Int }.fold({ }, { fail("no frame: $it") })
                }
                if (round >= WARM_UP) ours += allocated() - before
            }
            assertEquals(2L * (WARM_UP + ROUNDS) * RECEIVES * TickCodec.SIZE, got)
            compare("receive", RECEIVES, ours, cores, RECEIVED_EXTRA_MAX_BYTES)
        }

    // A read lends the stream's bytes guarded (the lease is a number, the block's receiver inlined): the no-wait path allocates nothing.
    @Test
    fun aReadOnASessionStreamLendsGuardedBytesAndAllocatesNothing() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val (rawSend, raw) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            var oursTaken = 0L
            var coresTaken = 0L
            val ours = ArrayList<Long>()
            val cores = ArrayList<Long>()
            repeat(WARM_UP + ROUNDS) { round ->
                // The peer sends RECEIVES frames to each stream a round: a read takes what is there, so a round reads until its share is taken.
                val want = (round + 1L) * RECEIVES * TickCodec.SIZE
                var before = allocated()
                while (coresTaken < want) {
                    raw
                        .read {
                            coresTaken += remaining
                            skip()
                        }.fold({ }, { fail("no bytes: $it") })
                }
                if (round >= WARM_UP) cores += allocated() - before
                before = allocated()
                while (oursTaken < want) {
                    stream.receive
                        .read {
                            oursTaken += remaining
                            skip()
                        }.fold({ }, { fail("no bytes: $it") })
                }
                if (round >= WARM_UP) ours += allocated() - before
            }
            // A read that finds its bytes lends them and allocates nothing; one that must wait suspends, which costs a continuation, so
            // how many of a round's reads wait is the peer's timing, not the stream's. The smallest round is the no-wait path (a C2 compile
            // request can charge string resolution to the thread in one round, never in all).
            println(
                "[webtransport stream read allocation] $RECEIVES frames per round: ours ${ours.joinToString()} B; " +
                    "the core's ${cores.joinToString()} B",
            )
            assertEquals(0L, ours.min(), "read rounds ${ours.joinToString()} B")
            assertTrue(ours.min() <= cores.min(), "ours ${ours.min()} B, the core's ${cores.min()} B")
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
                repeat((WARM_UP + ROUNDS) * RECEIVES) {
                    if (incoming.send.seam.writeValue(Tick, TickCodec) !== StreamWrite.Written) return
                }
                incoming.send.closeWrite()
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

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    // Of the test's one thread: reading it allocates nothing.
    private fun allocated(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())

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
        val DRAIN = 20.milliseconds

        // Measured on a Mac (JVM 21, `http3AllocationTest`): the stream adds 0 B to the core's 128 B send and 408 B
        // receive (a 16-byte frame, its waits included). Its own suspend frame was 80 B a send and 56 B a receive before both were inlined.
        const val SENT_EXTRA_MAX_BYTES = 0L
        const val RECEIVED_EXTRA_MAX_BYTES = 0L
    }
}
