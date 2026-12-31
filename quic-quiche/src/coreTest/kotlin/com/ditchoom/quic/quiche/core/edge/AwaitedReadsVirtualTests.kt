@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicLinkedStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReceiverPlace
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.quic.quiche.core.edge.End as Side

/**
 * When a client on a quiet path speaks up: once a read awaits the peer's reply, and in the same time whichever of the three
 * readers made it (a suspended read, a link's, a callback's); never for a reader that only holds its stream, whose consumer wants
 * nothing now, or whose stream only the peer sends on.
 */
class AwaitedReadsVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aPendingReadSpeaksUp() =
        quiet(SPOKEN) { stream, got ->
            launch { while (true) stream.receive.seam.read { got.add(it) } }
        }

    @Test
    fun aLinksPendingReadSpeaksUp() =
        quiet(SPOKEN) { stream, got ->
            linkReading(stream, got, ReadsOf.All)
        }

    @Test
    fun aCallbackSpeaksUp() =
        quiet(SPOKEN) { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive.receive(Callback(got, ReceiverPlace.Handlers, Takes.All)))
        }

    @Test
    fun aCallbackOnTheLoopSpeaksUp() =
        quiet(SPOKEN) { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive.receive(Callback(got, ReceiverPlace.Loop, Takes.All)))
        }

    /** A callback that left part of a message waits for the rest of it, as a read that needs more bytes does. */
    @Test
    fun aCallbackThatWaitsForTheRestOfAMessageSpeaksUp() =
        quiet(SPOKEN) { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive.receive(Callback(got, ReceiverPlace.Handlers, Takes.None)))
        }

    @Test
    fun aStreamWhoseReadWasAnsweredStaysSilent() =
        quiet(SILENT) { stream, got ->
            launch { stream.receive.seam.read { got.add(it) } }
        }

    @Test
    fun aLinkThatWantsNothingNowStaysSilent() =
        quiet(SILENT) { stream, got ->
            linkReading(stream, got, ReadsOf.One)
        }

    @Test
    fun aReadOfAStreamThePeerOpenedToSendOnStaysSilent() = quietPeerStream { stream, got -> while (true) stream.seam.read { got.add(it) } }

    @Test
    fun aCallbackOfAStreamThePeerOpenedToSendOnStaysSilent() =
        quietPeerStream { stream, got ->
            assertEquals(StreamReceive.Receiving, stream.receive(Callback(got, ReceiverPlace.Handlers, Takes.All)))
            awaitCancellation()
        }

    // ---- the rig ----

    private enum class ReadsOf { One, All }

    private enum class Takes { None, All }

    /** What a reader was given, in bytes. */
    private class Got {
        var bytes = 0

        fun add(from: ReadBuffer) {
            bytes += from.remaining()
            from.position(from.limit())
        }
    }

    private class Callback(
        private val got: Got,
        private val place: ReceiverPlace,
        private val takes: Takes,
    ) : QuicStreamReceiver {
        override fun placeFor(held: ReadBuffer): ReceiverPlace = place

        override fun onBytes(bytes: ReadBuffer) =
            when (takes) {
                Takes.All -> got.add(bytes)
                Takes.None -> got.bytes = bytes.remaining()
            }

        override fun onEnd(end: End) = Unit
    }

    private fun CoroutineScope.linkReading(
        stream: QuicStream,
        got: Got,
        reads: ReadsOf,
    ) {
        launch {
            (stream as QuicLinkedStream).onLink { link ->
                val into = BufferFactory.deterministic().allocate(64.bytes)
                var next = reads
                val to =
                    object : LinkReads {
                        override fun bytes(count: Int) {
                            got.bytes += count
                            into.resetForWrite()
                        }

                        override fun finished() {
                            next = ReadsOf.One
                        }

                        override fun ended(end: End) {
                            next = ReadsOf.One
                        }
                    }
                try {
                    do link.read(into, to) while (next == ReadsOf.All)
                    awaitCancellation()
                } finally {
                    into.freeIfNeeded()
                    link.close()
                }
            }
        }
    }

    /**
     * A stream the server opened and sent one byte on, which the client [read]s and the server leaves at that: within [WATCHED] of
     * the byte's arrival the client's datagrams come at the [expected] times after it.
     */
    private fun quiet(
        expected: List<Duration>,
        read: suspend CoroutineScope.(QuicStream, Got) -> Unit,
    ) = quietAfter(expected, {
        it.open().getOrElse { throw AssertionError("no stream: $it") }.send
    }) { stream, got -> read(stream as QuicStream, got) }

    private fun quietPeerStream(read: suspend CoroutineScope.(QuicReceiveStream, Got) -> Unit) =
        quietAfter(SILENT, {
            it.openUni().getOrElse { throw AssertionError("no stream: $it") }
        }) { stream, got -> read(stream as QuicReceiveStream, got) }

    private fun quietAfter(
        expected: List<Duration>,
        open: suspend (CoreQuicConnection) -> QuicSendStream,
        read: suspend CoroutineScope.(QuicIncomingStream, Got) -> Unit,
    ) = VirtualPair.with(options) { pair ->
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        val got = Got()
        val reading =
            launch {
                client.acceptEachStream {
                    val stream = this
                    coroutineScope {
                        read(stream, got)
                        awaitCancellation()
                    }
                }
            }
        launch { open(server).seam.write(one(), SendEnd.More) }
        pair.runUntil { got.bytes == 1 }
        // The acknowledgement of the byte leaves first.
        pair.runFor(1.seconds)
        val quietSince = pair.sentBy(Side.Server).last().at + pair.oneWay.inWholeNanoseconds
        val from = pair.now()
        pair.runFor(WATCHED)
        val spoken = pair.sentBy(Side.Client, from).map { (it.at - quietSince).nanoseconds }
        assertEquals(expected.size, spoken.size, "the client spoke at $spoken after the last arrival")
        expected.zip(spoken).forEach { (due, at) -> assertTrue(at >= due && at < due + LATE, "spoke at $spoken, due at $expected") }
        reading.cancel()
    }

    private companion object {
        val WATCHED = 3.seconds
        val LATE = 200.milliseconds
        val SPOKEN = listOf(2.seconds)
        val SILENT = emptyList<Duration>()

        fun one(): ReadBuffer =
            BufferFactory.deterministic().allocate(1.bytes).apply {
                writeByte(1)
                resetForRead()
            }
    }
}
