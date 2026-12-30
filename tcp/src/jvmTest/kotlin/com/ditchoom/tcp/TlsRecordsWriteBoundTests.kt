@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.LocalStall
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.runBlocking
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The bound of a message that takes several writes is one bound: a peer that drains one byte a second, on a clock moved by hand, is given
 * what is left of it at each write, and a bound that has run out is given as none: the socket takes what it takes at once, and a step it cannot
 * take is a write that timed out. The flight of a handshake and the last alert
 * are such messages.
 */
class TlsRecordsWriteBoundTests {
    private val bound = 3.seconds

    private class Drained(
        val records: TlsRecords,
        val timeouts: MutableList<Duration>,
        val clock: HandClock,
    )

    /** [TlsRecords] over [engine] whose peer takes one byte of a write, and one second of the hand clock for it. */
    private fun drainedByOneByteASecond(engine: SSLEngine): Drained {
        val clock = HandClock()
        val timeouts = ArrayList<Duration>()
        val records =
            TlsRecords(
                engine,
                rawRead = { _, _ -> error("nothing is read here") },
                rawWrite = { sealed, timeout ->
                    timeouts += timeout
                    // A byte takes a second: what is given less is a step that timed out.
                    if (timeout <
                        1.seconds
                    ) {
                        throw TransportException(TransportFailure.Timeout.Write(timeout, LocalStall.Unsupported, bytesTaken = 1))
                    }
                    sealed.byteBuffer.get()
                    clock.advance(1.seconds)
                    1
                },
                bufferFactory = BufferFactory.managed(),
                plaintexts = plaintextsOf(BufferFactory.managed()),
                ciphertextBytes = RECORD_ROOM,
                clock = clock,
                answerWithin = Duration.INFINITE,
            )
        return Drained(records, timeouts, clock)
    }

    private fun clientEngine(): SSLEngine =
        SSLContext
            .getInstance("TLS")
            .apply { init(null, arrayOf(TrustAll), null) }
            .createSSLEngine("localhost", 443)
            .apply { useClientMode = true }

    @Test
    fun aLastAlertIsGivenWhatIsLeftOfItsBoundAtEachWrite() {
        val client = clientEngine()
        val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
        handshakeEngines(client, server)
        client.closeOutbound()
        val drained = drainedByOneByteASecond(client)
        val failure = runCatching { runBlocking { drained.records.sendLastAlert(bound) } }.exceptionOrNull()
        assertEquals(listOf(3.seconds, 2.seconds, 1.seconds, Duration.ZERO), drained.timeouts, "the bound each write was given")
        assertIs<TransportFailure.Timeout.Write>((failure as TransportException).failure)
    }

    @Test
    fun aHandshakeFlightIsGivenWhatIsLeftOfItsBoundAtEachWrite() {
        val client = clientEngine()
        client.beginHandshake()
        val drained = drainedByOneByteASecond(client)
        val failure = runCatching { runBlocking { drained.records.sendHandshake(bound) { } } }.exceptionOrNull()
        assertEquals(listOf(3.seconds, 2.seconds, 1.seconds, Duration.ZERO), drained.timeouts, "the bound each write was given")
        assertIs<TransportFailure.Timeout.Write>((failure as TransportException).failure)
    }

    @Test
    fun anInfiniteBoundStaysInfiniteAtEveryWrite() {
        val client = clientEngine()
        client.beginHandshake()
        val drained = drainedByOneByteASecond(client)
        runBlocking { drained.records.sendHandshake(Duration.INFINITE) { } }
        assertEquals(setOf(Duration.INFINITE), drained.timeouts.toSet())
    }
}
