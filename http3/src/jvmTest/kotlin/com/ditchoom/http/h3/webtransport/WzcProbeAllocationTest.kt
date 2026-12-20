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
import com.ditchoom.io.read as ioRead
import com.ditchoom.io.Deadline
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.io.ScopedReads
import com.ditchoom.webtransport.WebTransportAppErrorCode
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
import com.ditchoom.quic.receive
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
@OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.quic.InternalQuicApi::class, com.ditchoom.io.ExperimentalIoApi::class)
class WzcProbeAllocationTest {
    @Test
    fun probe() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val (rawSend, raw) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            val (rawSend2, raw2) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend2.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            val stream2 = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream2.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val reads = NeutralReads(stream2.receive)
            val neutral =
                object : com.ditchoom.webtransport.WebTransportReceiveStream {
                    override val readPolicy: Deadline = stream2.receive.readPolicy
                    override val scopedReads: ScopedReads get() = reads
                    override fun stop(code: WebTransportAppErrorCode) = Unit
                }
            delay(1500)
            val a = ArrayList<Long>(); val b = ArrayList<Long>(); val c = ArrayList<Long>()
            var ta = 0L; var tb = 0L; var tc = 0L
            var na = 0; var nb = 0; var nc = 0
            repeat(WARM_UP + ROUNDS) { round ->
                val want = (round + 1L) * RECEIVES * TickCodec.SIZE
                var before = allocated(); val ra = na
                while (ta < want) { raw.ioRead { ta += remaining; skip() }.fold({ }, { fail("a $it") }); na++ }
                if (round >= WARM_UP) a += (allocated() - before) * 1000 + (na - ra)
                before = allocated(); val rb = nb
                while (tb < want) {
                    val got = stream.receive.readNextKeeping(Deadline.Within(5.seconds), ReadAtLeast.Any)
                    val buf = got as? ReadBuffer ?: fail("b $got")
                    tb += buf.remaining(); buf.position(buf.limit())
                    stream.receive.readKept(buf); nb++
                }
                if (round >= WARM_UP) b += (allocated() - before) * 1000 + (nb - rb)
                before = allocated(); val rc = nc
                while (tc < want) { neutral.ioRead { tc += remaining; skip() }.fold({ }, { fail("c $it") }); nc++ }
                if (round >= WARM_UP) c += (allocated() - before) * 1000 + (nc - rc)
            }
            println("[probe] raw core skip-all (B*1000+reads): ${a.joinToString()}")
            println("[probe] rich keeping skip-all: ${b.joinToString()}")
            println("[probe] neutral skip-all: ${c.joinToString()}")
        }

    // A client connection with one admitted session over it; the server reads every stream to its end and answers a
    // bidirectional one with the frames a receive test takes.
    private fun session(block: suspend (WebTransportSessionCore, QuicConnection) -> Unit) =
        recordedBlocking {
            withTimeout(60.seconds) {
                val options =
                    QuicOptions.Default.withPeerVerification(PeerVerification.Skipped).withIdleTimeout(IdleTimeout.After(30.seconds))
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
