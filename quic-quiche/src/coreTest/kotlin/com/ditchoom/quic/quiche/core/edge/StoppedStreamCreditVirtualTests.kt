package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Resettable
import com.ditchoom.io.testkit.isPeerReset
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.freeIfData
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The peer reads a stream, then resets it both ways (RESET_STREAM and STOP_SENDING) before our side finished it, on
 * real core ends over virtual time. Our close settles at once, the peer sees each stream once, and both ends let
 * the stream go in quiche too, so the peer's stream credit comes back and opens never wait for it.
 */
class StoppedStreamCreditVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(LIMIT.toUInt())))

    @Test
    fun streamsThePeerStopsAfterReadingCloseAtOnceAndGiveTheirCreditBack() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            var accepted = 0
            launch {
                // The accept loop ends with the connection, when the pair stops.
                runCatching {
                    while (true) {
                        val stream = serverSide.acceptStream()
                        accepted++
                        launch {
                            stream.read(1.seconds) { }
                            (stream as Resettable).reset(PEER_CODE)
                        }
                    }
                }
            }
            var done = 0
            var slowest = 0L
            launch {
                repeat(STREAMS) {
                    val stream = pair.client.connection.openStream()
                    stream.writeAvailableAndFree(payload(), 1.seconds)
                    val got = stream.read(1.seconds)
                    got.freeIfData()
                    assertTrue(got.isPeerReset(), "the peer's reset reached the reader: $got")
                    val asked = pair.now()
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { stream.close() }
                    slowest = maxOf(slowest, pair.now() - asked)
                    done++
                }
            }
            pair.runUntil(within = 60.seconds) { done == STREAMS }
            pair.runFor(200.milliseconds)
            assertTrue(slowest < 100.milliseconds.inWholeNanoseconds, "a close parked for ${slowest / 1_000_000} ms on a stopped stream")
            assertEquals(STREAMS, accepted, "the peer was handed each stream once")
        }

    @Test
    fun streamsThePeerAnsweredThenResetGiveTheirCreditBackWhicheverEndsFirst() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val gates = ArrayDeque<CompletableDeferred<Unit>>()
            launch {
                runCatching {
                    while (true) {
                        val stream = serverSide.acceptStream()
                        val gate = CompletableDeferred<Unit>().also { gates.addLast(it) }
                        launch {
                            stream.read(1.seconds) { }
                            stream.writeAvailableAndFree(payload(), 1.seconds)
                            (stream as OwnedHalfCloseable).finishWriting()
                            // Reset once our answer, FIN included, is acknowledged: our side is over before the peer's.
                            gate.await()
                            (stream as Resettable).reset(PEER_CODE)
                        }
                    }
                }
            }
            repeat(STREAMS) {
                var answered = false
                var closed = false
                launch {
                    val stream = pair.client.connection.openStream()
                    stream.writeAvailableAndFree(payload(), 1.seconds)
                    while (stream.read(1.seconds).also { got -> got.freeIfData() }.fold({ true }, { false })) {
                        Unit
                    }
                    answered = true
                    while (!closed) yield()
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { stream.close() }
                }
                pair.runUntil(within = 10.seconds) { answered && gates.isNotEmpty() }
                pair.runFor(pair.oneWay * 4)
                gates.removeFirst().complete(Unit)
                pair.runFor(pair.oneWay * 4)
                closed = true
                pair.runFor(pair.oneWay * 4)
            }
        }

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val LIMIT = 4
        const val STREAMS = 3 * LIMIT
        const val PAYLOAD = 32
        const val PEER_CODE = 7L
    }
}
