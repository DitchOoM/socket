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
import com.ditchoom.io.ScopedReads
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReadSeam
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
import com.ditchoom.quic.readEach
import com.ditchoom.quic.receive
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.buffer.ReadBuffer as Buffer
import com.ditchoom.io.read as ioRead

/**
 * What a read of the neutral WebTransport stream costs on the caller's thread, on a real QUIC connection, beside the core's own stream
 * read on the same connection, and what it copies. Its reads are lent the buffer QUIC's stream holds ([NeutralReads]): the buffer a
 * block is lent is the very one the stream answered (the same object, so the same memory), for every read, and what the block leaves
 * is the next read's. A read costs what the core's does, which parks on the connection's loop for the stream's next piece (192 B on
 * the JVM today), plus at most the neutral stream's own layers.
 */
@OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.quic.InternalQuicApi::class, com.ditchoom.io.ExperimentalIoApi::class)
class NeutralWebTransportReadAllocationTest {
    // A neutral read of a unit of what the stream holds is lent the stream's own buffer: the one QUIC's stream answered, for every read.
    @Test
    fun aNeutralReadIsLentTheBufferTheQuicStreamAnswered() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val recording = Recording(stream.receive.quic)
            val neutral = neutralOver(WebTransportReceiveStream(recording, stream.receive.live))
            delay(DRAIN * 25)
            var same = 0
            var reads = 0
            var taken = 0L
            while (taken < UNITS * TickCodec.SIZE) {
                neutral
                    .ioRead(atLeast = TickCodec.SIZE) {
                        if (unguarded() === recording.answered) same++
                        reads++
                        taken += TickCodec.SIZE
                        skip(TickCodec.SIZE)
                    }.fold({ }, { fail("no bytes: $it") })
            }
            println(
                "[neutral webtransport read copies] $reads reads, $same lent the buffer the QUIC stream answered, ${recording.buffers} answered",
            )
            assertEquals(reads, same, "a read was lent a buffer other than the one the QUIC stream answered: bytes were copied")
        }

    // The neutral read beside the core's own, interleaved: its cost is the core's plus at most [NEUTRAL_EXTRA_MAX_BYTES] a read.
    @Test
    fun aNeutralReadCostsTheCoresReadAndNoMoreThanItsLayers() =
        session { core, quic ->
            val stream = (core.streams.openBidi() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
            check(stream.send.write(Tick, TickCodec, SendEnd.Finish) === WebTransportWrite.Written)
            val (rawSend, raw) = quic.open().getOrElse { fail("no stream was opened: $it") }
            check(rawSend.seam.writeValue(Tick, TickCodec, SendEnd.Finish) === StreamWrite.Written)
            val neutral = neutralOver(stream.receive)
            delay(DRAIN * 25)
            var sink = 0L
            val ours = ArrayList<Long>()
            val cores = ArrayList<Long>()
            repeat(WARM_UP + ROUNDS) { round ->
                var before = allocated()
                repeat(
                    READS,
                ) { raw.ioRead(atLeast = TickCodec.SIZE) { sink += readLong() + readLong() }.fold({ }, { fail("no bytes: $it") }) }
                if (round >= WARM_UP) cores += allocated() - before
                before = allocated()
                repeat(
                    READS,
                ) { neutral.ioRead(atLeast = TickCodec.SIZE) { sink += readLong() + readLong() }.fold({ }, { fail("no bytes: $it") }) }
                if (round >= WARM_UP) ours += allocated() - before
            }
            val core = cores.sorted()[cores.size / 2]
            val extra = ours.sorted()[ours.size / 2] - core
            println(
                "[neutral webtransport read allocation] $READS reads per round, ours ${ours.joinToString()} B; " +
                    "the core's ${cores.joinToString()} B; ours adds ${extra.toDouble() / READS} B each ($sink)",
            )
            assertTrue(
                core <= READS * CORE_READ_MAX_BYTES,
                "the core's read took ${core.toDouble() / READS} B each, more than $CORE_READ_MAX_BYTES (the read's watch is the read itself)",
            )
            assertTrue(
                extra <= READS * NEUTRAL_EXTRA_MAX_BYTES,
                "ours adds $extra B a round of $READS over the core's, more than $NEUTRAL_EXTRA_MAX_BYTES each",
            )
        }

    private fun neutralOver(rich: WebTransportReceiveStream): com.ditchoom.webtransport.WebTransportReceiveStream {
        val reads = NeutralReads(rich)
        return object : com.ditchoom.webtransport.WebTransportReceiveStream {
            override val readPolicy: Deadline = rich.readPolicy
            override val scopedReads: ScopedReads get() = reads

            override fun stop(code: WebTransportAppErrorCode) = Unit
        }
    }

    /** A QUIC read seam that remembers the buffer it last answered. */
    private class Recording(
        private val inner: QuicReadSeam,
    ) : QuicReadSeam by inner {
        var answered: Buffer? = null
        var buffers = 0

        override suspend fun readNextKeeping(
            policy: Deadline,
            atLeast: com.ditchoom.quic.ReadAtLeast,
        ): Any =
            inner.readNextKeeping(policy, atLeast).also {
                if (it is Buffer) {
                    answered = it
                    buffers++
                }
            }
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

    private fun allocated(): Long = AllocationWindows.allocatedBytes()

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
        const val READS = 400
        const val UNITS = 200L
        const val MAX_FRAME = 64
        val DRAIN = 20.milliseconds

        // Measured on a Mac (JVM 25, `http3AllocationTest`): the neutral stream's read costs 328 B beside the core's 192 B (the QUIC read's own
        // park on the connection's loop); the stream's layers (the session-aware read, the scoped reads) are the 136 B.
        const val NEUTRAL_EXTRA_MAX_BYTES = 144L

        // The core's read: the park's continuation, its dispatcher wrapper, the hold's Waiting and the job's watch node (192 B on the JVM,
        // `http3AllocationTest`; it was 208 B while the watch also made a lambda).
        const val CORE_READ_MAX_BYTES = 192L
    }
}
