@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.StreamReadGivenBack
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A read after the connection's end ends, whatever its block did with the bytes it was shown and however the end cut them.
 *
 * A block that used none of its bytes makes the next read need one byte more than it was shown, and the bytes the end holds are
 * not joined, so a piece of exactly the buffer's room (the end reads out at most that much at a time) can never meet it. The read
 * was then given the same piece back, asked again for it with no wait between, and never ended; it held the loop it ran on.
 * After the end the read is answered by what it really needs: the rest is lent one last time, then the end.
 */
class ReadAfterEndVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /**
     * Counts the give-backs told. Facts are told on a lane of their own, so a throw here would never reach the reader: past
     * [LIMIT] it frees what the end holds for its streams instead, which turns the reader's next take into the stream's end, so
     * a read that spins fails the assertion on [ranAway] and does not hang.
     */
    private class Spin : Observer {
        @Volatile var givenBack = 0

        @Volatile var ranAway: String? = null

        @Volatile var cut: () -> Unit = {}

        override fun seen(event: Observed) {
            if (event !is StreamReadGivenBack) return
            if (++givenBack > LIMIT && ranAway == null) {
                ranAway =
                    "the read gave back ${event.had.inWholeBytes} bytes it was shown for ${event.needed.inWholeBytes}, " +
                    "$givenBack times with no wait between"
                cut()
            }
        }
    }

    private fun watch(spin: Spin): Watch = TransportConfig.Default.observe(AllLayers.Debug, spin).watch

    /** What the peer does with the stream after its bytes. */
    private enum class Ending { Fin, Reset, Open }

    /** What a block does with the bytes it is shown. */
    private enum class Uses { None, Some, All }

    private class Seen {
        var runs = 0
        var shown = 0L

        /** The next byte the stream's pattern gives: every byte a block used must be this one. */
        var used = 0L
        var outOfOrder: String? = null
    }

    private fun Lent.take(
        seen: Seen,
        uses: Uses,
    ) {
        seen.runs++
        seen.shown += remaining
        val count =
            when (uses) {
                Uses.None -> 0
                Uses.Some -> remaining / 2
                Uses.All -> remaining
            }
        repeat(count) {
            val got = readByte()
            if (got != seen.used.toByte() && seen.outOfOrder == null) seen.outOfOrder = "byte ${seen.used} was $got"
            seen.used++
        }
    }

    private fun pattern(size: Int) =
        BufferFactory.Default.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    /**
     * The client sends [size] bytes, ends the stream as [ending] says and closes; the server, whose end holds them, reads them
     * with blocks that [uses] bytes. The read ends, every byte a block used came once and in order, and the end's memory is freed.
     */
    private fun readsAfterTheEnd(
        size: Int,
        ending: Ending,
        uses: Uses,
    ) {
        val spin = Spin()
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watch(spin), clocks = it) }, serverFactory = factory) { pair ->
            val server = pair.accept()
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(pattern(size), 1.hours)
                when (ending) {
                    Ending.Fin -> stream.finishWriting()
                    Ending.Reset -> stream.reset(RESET_CODE)
                    Ending.Open -> Unit
                }
                pair.client.connection.close(QuicError.NoError)
            }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            spin.cut = { (server.end() as EdgeEnd.Ended).held.freeAll() }
            val seen = Seen()
            var end: End? = null
            launch {
                val receive = receiveOf(server)
                end = receive.readEach { take(seen, uses) }
            }
            pair.runUntil { end != null }
            val case = "$size bytes, $ending, blocks that use ${uses.name.lowercase()}"
            assertEquals(null, spin.ranAway, "a read after the end must not spin ($case)")
            assertEquals(null, seen.outOfOrder, "every byte a block used came in order ($case)")
            assertIs<End>(end, case)
            assertTrue(seen.runs <= MAX_RUNS, "the blocks ran ${seen.runs} times ($case)")
            if (uses == Uses.All && ending == Ending.Fin) assertEquals(size.toLong(), seen.used, "all of it was used ($case)")
            server.edge.giveUp()
            val unfreed = factory.unfreedAfter(5.seconds)
            assertTrue(unfreed.isEmpty(), "what the end held is freed ($case): $unfreed")
        }
    }

    private suspend fun receiveOf(server: CoreConnection): CoreReceiveStream =
        when (val it = PublicStreams(server, server.codes).incoming(server.halves.accept())) {
            is CoreReceiveStream -> it
            is CoreBidiStream -> it.receive
        }

    @Test
    fun aHeldPieceOfExactlyTheBuffersRoomThatNoBlockUsedIsLentOnceMoreThenTheReadEnds() = readsAfterTheEnd(ROOM, Ending.Fin, Uses.None)

    @Test
    fun everyBlockThatUsesNoneSomeOrAllOfWhatTheEndHeldEndsItsReadAtEveryPieceSizeAndEnding() {
        for (size in listOf(ROOM - 1, ROOM, ROOM + 1, 3 * ROOM + 7)) {
            for (ending in Ending.entries) {
                for (uses in Uses.entries) readsAfterTheEnd(size, ending, uses)
            }
        }
    }

    @Test
    fun aFrameOneByteLongerThanTheBuffersRoomIsGatheredFromTheHeldPiecesAndDecoded() {
        val spin = Spin()
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watch(spin), clocks = it) }, serverFactory = factory) { pair ->
            val server = pair.accept()
            val text = "x".repeat(ROOM - 1)
            launch {
                val stream = pair.client.connection.openStream()
                val frame = Framed.bytesOf(text)
                stream.writeFully(
                    BufferFactory.Default
                        .allocate(frame.size.bytes)
                        .apply { writeBytes(frame) }
                        .also { it.resetForRead() },
                    1.hours,
                )
                stream.finishWriting()
                pair.client.connection.close(QuicError.NoError)
            }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            spin.cut = { (server.end() as EdgeEnd.Ended).held.freeAll() }
            var length = -1
            launch { length = receiveOf(server).read(Framed) { it.length }.fold({ it }, { -2 }) }
            pair.runUntil { length != -1 }
            assertEquals(null, spin.ranAway, "a frame read after the end must not spin")
            assertEquals(text.length, length, "the whole frame was gathered from the pieces the end held")
            server.edge.giveUp()
            assertTrue(factory.unfreedAfter(5.seconds).isEmpty(), "what the end held is freed")
        }
    }

    private companion object {
        const val ROOM = 65_536

        /** A reader that uses half of what it is shown is shown less at a time: 11 times here over 192 KiB. A spin has no end. */
        const val LIMIT = 16

        /** A block that uses half of what it is shown runs about log2(size) times; a spin is far past this. */
        const val MAX_RUNS = 40
        const val RESET_CODE = 7L
    }
}
