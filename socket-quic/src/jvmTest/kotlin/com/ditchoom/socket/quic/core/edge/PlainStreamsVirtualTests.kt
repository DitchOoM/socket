package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.PmtuDiscovery
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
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
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(120.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            incomingStreams = IncomingStreams.Accept(),
        )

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
            val handling = launch { server.handleStreams { incoming -> echo(incoming as QuicStream) } }
            try {
                var done = false
                launch {
                    var previous = client.openStream().getOrElse { throw AssertionError("no stream: $it") }
                    repeat(STREAMS) {
                        val next = client.openStream().getOrElse { throw AssertionError("no stream: $it") }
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
        assertIs<StreamWrite.Written>(stream.send.seam.write(bytes(REPLY), SendEnd.Finish))
        assertEquals(ScopedRead.End.PeerFinished, stream.receive.seam.readEach { })
    }

    private suspend fun echo(stream: QuicStream) {
        var got = 0
        stream.receive.seam.readEach { got += it.remaining() }
        stream.send.seam.write(bytes(got), SendEnd.Finish)
    }

    private fun bytes(size: Int) =
        BufferFactory.Default.allocate(size).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val REPLY = 32
        const val STREAMS = 64
    }
}
