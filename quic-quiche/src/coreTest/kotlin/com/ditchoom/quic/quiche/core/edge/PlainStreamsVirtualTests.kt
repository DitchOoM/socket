package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The plain-form streams a connection lists for its block's end, on a real core client and server on virtual time:
 * each step is placed, so the order the test names is the order that runs.
 */
class PlainStreamsVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /**
     * Each stream opens while the one before it is still open, as concurrent requests do, and only then does the one
     * before finish: the newest listed stream is always open. The connection lists the open ones for its block's end,
     * and must let the finished ones behind them go, or it holds every stream it ever opened.
     */
    @Test
    fun finishedPlainStreamsBehindAnOpenOneAreNotHeld() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val handling = launch { server.acceptEachStream { echo(this as QuicStream) } }
            try {
                var done = false
                launch {
                    var previous = client.open().getOrElse { throw AssertionError("no stream: $it") }
                    repeat(STREAMS) {
                        val next = client.open().getOrElse { throw AssertionError("no stream: $it") }
                        finish(previous)
                        previous = next
                    }
                    done = true
                }
                pair.runUntil { done }
                // The last one stays open; the one before it finished but nothing opened since to drop it.
                val listed = client.plainListed()
                assertTrue(listed <= 2, "$listed plain-form streams listed, $STREAMS of them finished")
            } finally {
                handling.cancel()
            }
        }

    private suspend fun finish(stream: QuicStream) {
        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(REPLY), SendEnd.Finish))
        assertEquals(ScopedRead.End.PeerFinished, stream.receive.seam.readEach { })
    }

    private suspend fun echo(stream: QuicStream) {
        var got = 0
        stream.receive.seam.readEach { got += it.remaining() }
        stream.send.seam.writeAndFree(bytes(got), SendEnd.Finish)
    }

    private fun bytes(size: Int) =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val REPLY = 32
        const val STREAMS = 64
    }
}
