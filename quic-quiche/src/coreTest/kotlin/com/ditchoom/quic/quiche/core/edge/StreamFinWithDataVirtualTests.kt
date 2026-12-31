package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Resettable
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.echoStream
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.write
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.End as StreamEnd
import com.ditchoom.quic.quiche.read as byteRead

/**
 * A stream whose bytes and FIN were read together is ended for its next read at once: the end is not one more turn of the
 * loop away. Counted, on a real core client and server on virtual time: the datagrams the server leaves in, the stream
 * operations queued for the loop, and the state the read's buffer is in as its block returns. The ends that are not the
 * peer's FIN with its data (the FIN alone later, a reset after data, a block that takes part of what is there) are
 * unchanged, and so is the end of several streams in one pass.
 */
class StreamFinWithDataVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun theLastReadOfAStreamThatTookEverythingLeavesItsBufferSpentAsItsBlockReturns() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch { echoStream(serverSide.acceptStream()) }
            val (send, receive) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream: $it") }
            val stream = receive as CoreReceiveStream
            var stateAtReturn: ReadHold? = null
            var next: Any? = null
            launch {
                send.write(request(), SendEnd.Finish)
                while (next == null) {
                    val read = stream.read { skip() }
                    if (stateAtReturn == null) stateAtReturn = stream.inbox().holdNow()
                    read.fold({ }, { next = it })
                }
            }
            pair.runUntil { next != null }
            assertIs<StreamEnd.PeerFinished>(next)
            assertTrue(
                stateAtReturn is ReadHold.Spent,
                "as the block of the read that took the bytes and the FIN returned, the buffer was $stateAtReturn",
            )
        }

    @Test
    fun aFinThatComesAloneLaterEndsTheReadThatWaitedForIt() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch { echoStream(serverSide.acceptStream()) }
            val (send, receive) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream: $it") }
            val stream = receive as CoreReceiveStream
            var got = 0
            var ended: Any? = null
            launch {
                send.write(request(), SendEnd.More)
                while (ended == null) {
                    stream
                        .read {
                            got += remaining
                            skip()
                        }.fold({ }, { ended = it })
                }
            }
            pair.runFor(300.milliseconds)
            assertEquals(REQUEST, got, "the echo of the bytes came before any end")
            assertEquals(null, ended)
            launch { send.closeWrite() }
            pair.runUntil { ended != null }
            assertIs<StreamEnd.PeerFinished>(ended)
            assertEquals(REQUEST, got)
        }

    @Test
    fun aResetAfterDataIsNotACleanEnd() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val gate = CompletableDeferred<Unit>()
            launch {
                val stream = serverSide.acceptStream()
                stream.byteRead(1.hours) { }
                stream.writeFully(request(), 10.seconds)
                gate.await()
                (stream as Resettable).reset(CODE)
            }
            val (send, receive) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream: $it") }
            val stream = receive as CoreReceiveStream
            var got = 0
            var ended: Any? = null
            launch {
                send.write(request(), SendEnd.More)
                while (ended == null) {
                    stream
                        .read {
                            got += remaining
                            skip()
                        }.fold({ }, { ended = it })
                }
            }
            pair.runFor(300.milliseconds)
            assertEquals(REQUEST, got)
            assertEquals(null, ended)
            gate.complete(Unit)
            pair.runUntil { ended != null }
            assertEquals(QuicAppErrorCode(CODE), assertIs<StreamEnd.PeerReset>(ended).code)
        }

    @Test
    fun aReaderThatTakesLessThanIsThereGetsTheRestAndThenTheEnd() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch { echoStream(serverSide.acceptStream()) }
            val (send, receive) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream: $it") }
            val stream = receive as CoreReceiveStream
            var got = 0
            var reads = 0
            var ended: Any? = null
            launch {
                send.write(request(), SendEnd.Finish)
                while (ended == null) {
                    stream
                        .read {
                            reads++
                            val take = minOf(TAKE, remaining)
                            got += take
                            skip(take)
                        }.fold({ }, { ended = it })
                }
            }
            pair.runUntil { ended != null }
            assertIs<StreamEnd.PeerFinished>(ended)
            assertEquals(REQUEST, got, "every byte was read though each read took only $TAKE")
            assertEquals((REQUEST + TAKE - 1) / TAKE, reads)
        }

    @Test
    fun severalStreamsThatEndInOnePassAllEndAndLetTheirEntriesGo() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch {
                try {
                    serverSide.eachStream { stream -> launch { echoStream(stream) } }
                } catch (closed: com.ditchoom.quic.QuicCloseException) {
                    Unit
                }
            }
            val ends = ArrayList<Any>()
            repeat(STREAMS) { index -> launch { ends += echoOf(pair, index) } }
            pair.runUntil { ends.size == STREAMS }
            assertTrue(ends.all { it is StreamEnd.PeerFinished }, "$ends")
            pair.runFor(200.milliseconds)
            val probe = LiveCount()
            pair.client.connection.conn
                .submit(probe, com.ditchoom.quic.quiche.core.conn.CallerPlace.HandToLoop)
            pair.runFor(10.milliseconds)
            assertTrue(probe.count <= 1, "${probe.count} of $STREAMS finished streams still hold an entry")
        }

    private class LiveCount : com.ditchoom.quic.quiche.core.conn.ConnWork() {
        var count = -1

        override fun run(inside: com.ditchoom.quic.quiche.core.conn.Inside) {
            count = inside.streams.liveStreams()
        }

        override fun gone(end: com.ditchoom.quic.quiche.core.life.ConnEnd) = Unit
    }

    /** Opens a stream on the client, writes the request with the FIN, and reads the echo to the end it meets. */
    private suspend fun echoOf(
        pair: VirtualPair,
        index: Int,
    ): Any {
        val (send, receive) =
            pair.client.connection
                .public()
                .open()
                .getOrElse { error("no stream: $it") }
        send.write(request(), SendEnd.Finish)
        val stream = receive as CoreReceiveStream
        var got = 0
        while (true) {
            var end: Any? = null
            stream
                .read {
                    got += remaining
                    skip()
                }.fold({ }, { end = it })
            end?.let {
                assertEquals(REQUEST, got, "stream $index")
                return it
            }
        }
    }

    private fun request() =
        BufferFactory.deterministic().allocate(REQUEST.bytes).apply {
            repeat(REQUEST) { writeByte(1) }
            resetForRead()
        }

    private companion object {
        const val REQUEST = 64
        const val TAKE = 10
        const val CODE = 7L
        const val STREAMS = 8
    }
}
