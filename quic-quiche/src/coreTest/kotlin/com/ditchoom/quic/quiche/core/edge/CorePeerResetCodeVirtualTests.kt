package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.testkit.peerResetOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The peer's RESET_STREAM code reaches the reader, on a real core client and server on virtual time: a read of a live
 * stream the peer reset returns the reset and the stream's reads record its code, and so does a read made after the
 * connection ended, from what the end held for the stream.
 */
class CorePeerResetCodeVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aReadOfALiveStreamThePeerResetCarriesThePeersCode() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val stream = pair.client.connection.openStream()
            written(pair, stream)
            resetByServer(pair, serverSide)
            val reads = StreamReads()
            assertIs<PeerReset.NotMet>(reads.reset.value(), "no read met the reset yet")
            assertEquals<Any?>(
                QuicAppErrorCode(CODE),
                readOnce(pair, stream, reads).peerResetOrNull()?.code,
                "the read carries the reset's code",
            )
            assertEquals(QuicAppErrorCode(CODE), assertIs<PeerReset.Reset>(reads.reset.value()).code)
        }

    @Test
    fun aReadAfterTheConnectionEndedCarriesTheCodeOfTheResetTheEndHeld() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val stream = pair.client.connection.openStream()
            written(pair, stream)
            resetByServer(pair, serverSide)
            var closed = false
            launch {
                serverSide.close(QuicError.ApplicationError(1L))
                closed = true
            }
            pair.runUntil { closed && pair.client.connection.end() is EdgeEnd.Ended }
            val reads = StreamReads()
            assertEquals<Any?>(
                QuicAppErrorCode(CODE),
                readOnce(pair, stream, reads).peerResetOrNull()?.code,
                "the reset the end held for the stream",
            )
            assertEquals(QuicAppErrorCode(CODE), assertIs<PeerReset.Reset>(reads.reset.value()).code)
        }

    /** The server accepts the client's stream and resets it with [CODE]; the pair runs until the reset left. */
    private suspend fun CoroutineScope.resetByServer(
        pair: VirtualPair,
        serverSide: CoreConnection,
    ) {
        var reset = false
        launch {
            serverSide.acceptStream().reset(CODE)
            reset = true
        }
        pair.runUntil { reset }
        pair.runFor(pair.oneWay * 4)
    }

    /** One read of [stream] as its own reads make it, so [reads] records what it met. */
    private suspend fun CoroutineScope.readOnce(
        pair: VirtualPair,
        stream: QuicByteStream,
        reads: StreamReads,
    ): Outcome<ReadBuffer> {
        var result: Outcome<ReadBuffer>? = null
        launch { result = pair.client.connection.read(stream.streamId, 1.hours, reads) }
        pair.runUntil { result != null }
        return checkNotNull(result)
    }

    private suspend fun CoroutineScope.written(
        pair: VirtualPair,
        stream: QuicByteStream,
    ) {
        var done = false
        launch {
            val one =
                BufferFactory
                    .deterministic()
                    .allocate(1.bytes)
                    .apply { writeByte(1) }
                    .also { it.resetForRead() }
            stream.writeFully(one, 1.hours)
            done = true
        }
        pair.runUntil { done }
    }

    private companion object {
        const val CODE = 0x10cL
    }
}
