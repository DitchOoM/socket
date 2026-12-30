package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerRoom
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The credit of a whole connection, on a real core client and server on virtual time: a server with streams it does not read still gives
 * credit for the one it reads, and says how long its peer has had room to send ([PeerRoom]).
 */
class ConnectionRoomTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private val limits =
        FlowControl.Default
            .withInitialMaxData(1.MiB)
            .withMaxConnectionWindow(window(1.MiB))
            .withInitialMaxStreamDataBidiRemote(STREAM.KiB)

    /** Writes until the test is over. */
    private fun CoroutineScope.sends(on: QuicByteStream): Job =
        launch { runCatching { while (true) on.writeAvailableAndFree(bytes(16 * 1024), 1.hours) }.let { } }

    private fun CoroutineScope.reads(
        from: QuicByteStream,
        got: (Int) -> Unit,
    ): Job =
        launch {
            while (true) {
                val read = from.read(1.hours).bufferOrNull() ?: break
                got(read.remaining())
                read.freeIfNeeded()
            }
        }

    /** Red against a quiche built without `0124-connection-credit-follows-reads.patch`. */
    @Test
    fun aStreamThatIsReadGoesOnBesideUnreadOnes() =
        VirtualPair.with(options, serverOptions = { it.withFlowControl(limits) }) { pair ->
            val server = pair.accept()
            val writers = ArrayList<Job>()
            repeat(3) {
                writers += sends(pair.client.connection.openStream())
                opened(pair) { server.acceptStream() }
            }
            pair.runFor(5.seconds)
            writers += sends(pair.client.connection.openStream())
            val incoming = opened(pair) { server.acceptStream() }
            var got = 0L
            val reader = reads(incoming) { got += it }
            pair.runUntil(within = 60.seconds) { got > 4 * STREAM * 1024 }
            (writers + reader).forEach { it.cancel() }
        }

    @Test
    fun theServerSaysHowLongItsPeerHadNoRoom() =
        VirtualPair.with(options, serverOptions = { it.withFlowControl(limits) }) { pair ->
            val server = pair.accept()
            val room = server.public() as PeerRoom
            val writers = ArrayList<Job>()
            val incoming = ArrayList<QuicByteStream>()
            repeat(4) { opened ->
                assertEquals(Duration.ZERO, room.heldBack(), "$opened streams of a quarter of the window each")
                assertTrue(room.givesRoom())
                writers += sends(pair.client.connection.openStream())
                incoming += opened(pair) { server.acceptStream() }
                pair.runFor(5.seconds)
            }
            assertFalse(room.givesRoom(), "all of the window is unread")
            val before = room.heldBack()
            pair.runFor(20.seconds)
            assertEquals(before + 20.seconds, room.heldBack())
            val readers = incoming.map { reads(it) { } }
            pair.runFor(5.seconds)
            assertTrue(room.givesRoom())
            val inAll = room.heldBack()
            assertTrue(inAll < before + 21.seconds, "it has room since the first of it was read: $inAll")
            pair.runFor(5.seconds)
            assertEquals(inAll, room.heldBack(), "no more while everything is read")
            (writers + readers).forEach { it.cancel() }
        }

    /** Runs [open] to its answer, passing the pair's loops meanwhile. */
    private suspend fun <S : Any> CoroutineScope.opened(
        pair: VirtualPair,
        open: suspend () -> S,
    ): S {
        var made: S? = null
        launch { made = open() }
        pair.runUntil { made != null }
        return checkNotNull(made)
    }

    private fun window(size: ByteCount): FlowWindow = (FlowWindow.of(size) as FlowWindow.Made.Ok).window

    private fun bytes(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val STREAM = 256
    }
}
