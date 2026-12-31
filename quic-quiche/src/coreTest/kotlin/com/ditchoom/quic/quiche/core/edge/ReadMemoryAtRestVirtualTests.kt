@file:OptIn(InternalIoApi::class, InternalQuicApi::class, InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.IdleMemory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheStreamIter
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The read memory of a connection with a buffer factory of its own: one buffer serves a burst of reads, and it is back at the factory
 * once nothing was read for [IdleMemory.KEPT_NANOS] at least and twice that at most, at once when the connection ends. A stream that
 * waits longer holds none, whichever reader waits, and one that leaves bytes keeps it with them.
 */
class ReadMemoryAtRestVirtualTests {
    @Test
    fun aParkedReadThatWaitsLongHoldsNoMemoryBeforeItsBytesNorAfter() =
        atRest(0) { stream, got ->
            launch { stream.eachRead { got.all(it) } }
        }

    @Test
    fun aCallbackThatWaitsLongHoldsNoMemoryBeforeItsBytesNorAfter() =
        atRest(0) { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive.receive(Callback { got.all(it) }))
        }

    @Test
    fun aCallbackThatLeavesBytesKeepsTheirMemory() =
        atRest(1) { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive.receive(Callback { got.bytes = it.remaining() }))
        }

    @Test
    fun oneBufferServesABurstAndGoesBackBetweenFiveAndTenSecondsAfterIt() {
        val factory = ReadBuffers()
        onAnEcho(factory) { pair, echo ->
            repeat(BURST) { echo() }
            assertEquals(1, factory.made, "one take for the $BURST echoes of a burst")
            pair.runFor(KEPT - 100.milliseconds)
            assertEquals(1, factory.out, "kept: a next read may still come soon")
            pair.runFor(KEPT + 100.milliseconds)
            assertEquals(0, factory.out, "an idle connection holds none")
            echo()
            assertEquals(2, factory.made, "the next burst takes its own")
        }
        assertEquals(0, factory.out, "at once with the connection's end")
    }

    @Test
    fun readsThatKeepComingKeepTheirBuffer() {
        val factory = ReadBuffers()
        onAnEcho(factory) { pair, echo ->
            repeat(10) {
                echo()
                pair.runFor(KEPT - 100.milliseconds)
            }
            assertEquals(1, factory.made)
        }
    }

    @Test
    fun aConnectionThatNeverReadTakesNone() {
        val factory = ReadBuffers()
        VirtualPair.with(OPTIONS, clientFactory = factory) { pair ->
            pair.accept()
            pair.runFor(KEPT)
            assertEquals(0, factory.made)
        }
    }

    /** One stream, whose [body] sends some bytes and reads them back as often as it likes. */
    private fun onAnEcho(
        factory: BufferFactory,
        body: suspend (VirtualPair, suspend () -> Unit) -> Unit,
    ) = VirtualPair.with(OPTIONS, clientFactory = factory) { pair ->
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        val serving =
            launch {
                server.acceptEachStream {
                    val stream = this as QuicStream
                    var sending = 0
                    val got = Got()
                    while (stream.receive.seam
                            .read { got.all(it) }
                            .fold({ true }, { false })
                    ) {
                        while (sending < got.bytes / BYTES) {
                            sending++
                            stream.send.seam.write(someBytes(), SendEnd.More)
                        }
                    }
                }
            }
        val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
        val got = Got()
        body(pair) {
            val before = got.bytes
            val echo =
                launch {
                    stream.send.seam.write(someBytes(), SendEnd.More)
                    while (got.bytes < before + BYTES) stream.receive.seam.read { got.all(it) }
                }
            pair.runUntil { echo.isCompleted }
        }
        serving.cancel()
    }

    /** The FIN comes alone, after our side is over and acknowledged: quiche lets the stream go with the read that finds it. */
    @Test
    fun aStreamWhoseFinComesAloneIsNotListedByQuicheAfterItsRead() {
        val quiche = Listing()
        VirtualPair.with(OPTIONS, clientApi = quiche::around) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val finish = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.acceptEachStream {
                        val stream = this as QuicStream
                        stream.eachRead { it.position(it.limit()) }
                        stream.send.seam.write(someBytes(), SendEnd.More)
                        finish.await()
                        stream.send.seam.writeEnd()
                    }
                }
            val got = Got()
            var ended = 0
            repeat(STREAMS) {
                launch {
                    val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                    stream.send.seam.write(someBytes(), SendEnd.Finish)
                    stream.eachRead { got.all(it) }
                    ended++
                }
            }
            pair.runUntil { got.bytes == BYTES * STREAMS }
            pair.runFor(pair.oneWay * 4)
            finish.complete(Unit)
            pair.runUntil { ended == STREAMS }
            pair.runFor(pair.oneWay * 4)
            assertEquals(0, quiche.readable(), "streams quiche lists as readable once each was read to its end")
            serving.cancel()
        }
    }

    /** Asks a connection's quiche which streams it lists as readable. */
    private class Listing {
        private var ask: () -> Int = { error("no connection asked for its readable streams") }

        fun readable(): Int = ask()

        fun around(real: QuicheApi): QuicheApi =
            object : QuicheApi by real {
                override fun connReadable(conn: QuicheConn): QuicheStreamIter {
                    ask = {
                        val listed = real.connReadable(conn)
                        var n = 0
                        if (!listed.isExhausted) while (real.streamIterNextId(listed).fold(end = { false }, stream = { true })) n++
                        real.streamIterFree(listed)
                        n
                    }
                    return real.connReadable(conn)
                }
            }
    }

    /** What the peer sends after the stream was read dry finds memory again. */
    private fun atRest(
        heldAfter: Int,
        reads: CoroutineScope.(QuicStream, Got) -> Unit,
    ) {
        val factory = ReadBuffers()
        VirtualPair.with(OPTIONS, clientFactory = factory) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var peer: QuicStream? = null
            val serving =
                launch {
                    server.acceptEachStream {
                        peer = this as QuicStream
                        this.eachRead { it.position(it.limit()) }
                    }
                }
            val got = Got()
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            launch { stream.send.seam.write(someBytes(), SendEnd.More) }
            reads(stream, got)
            pair.runUntil { peer != null }
            pair.runFor(KEPT * 2)
            assertEquals(0, factory.out, "nothing arrived, so no memory waits for it")
            repeat(2) { round ->
                launch { checkNotNull(peer).send.seam.write(someBytes(), SendEnd.More) }
                pair.runUntil { got.bytes == BYTES * (round + 1) }
                pair.runFor(KEPT * 2)
                assertEquals(heldAfter, factory.out, "after ${got.bytes} bytes")
            }
            assertTrue(factory.made > 0, "the bytes were read into memory of the connection's factory")
            serving.cancel()
        }
        assertEquals(0, factory.out, "after the end")
    }

    /** Reads the stream to its end. */
    private suspend fun QuicStream.eachRead(block: (ReadBuffer) -> Unit) {
        while (receive.seam.read(block = block).fold({ true }, { false })) Unit
    }

    private class Got {
        var bytes = 0

        fun all(from: ReadBuffer) {
            bytes += from.remaining()
            from.position(from.limit())
        }
    }

    private class Callback(
        private val takes: (ReadBuffer) -> Unit,
    ) : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) = takes(bytes)

        override fun onEnd(end: End) = Unit
    }

    /** Counts the buffers of a read's size that are out. */
    private class ReadBuffers(
        private val real: BufferFactory = BufferFactory.deterministic(),
    ) : BufferFactory by real {
        var made = 0
        var out = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val buffer = real.allocate(size, byteOrder)
            if (size != LentBytes.ROOM.bytes) return buffer
            made++
            out++
            return Counted(buffer) { out-- }
        }
    }

    private class Counted(
        private val real: PlatformBuffer,
        private val freed: () -> Unit,
    ) : PlatformBuffer by real,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = real

        override fun freeNativeMemory() {
            freed()
            real.freeNativeMemory()
        }
    }

    private companion object {
        const val BYTES = 5
        const val STREAMS = 3
        const val BURST = 20
        val KEPT = IdleMemory.KEPT_NANOS.nanoseconds
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withIncomingStreams(IncomingStreams.Accept())

        fun someBytes(): PlatformBuffer =
            BufferFactory.deterministic().allocate(BYTES.bytes).apply {
                repeat(BYTES) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
