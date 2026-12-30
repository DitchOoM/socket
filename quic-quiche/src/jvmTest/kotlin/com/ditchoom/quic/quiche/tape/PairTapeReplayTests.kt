package com.ditchoom.quic.quiche.tape

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.TurnOrder
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.acceptStream
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A pair's tape is one thread's: played back, the same test asks for the same calls to the last one, whatever order it runs in, though
 * every id, port and key of the run is another. Two runs of one order make the same calls; another order makes others.
 */
class PairTapeReplayTests {
    private val before = TapeBook.mode

    @AfterTest
    fun back() {
        TapeBook.mode = before
    }

    /** Four streams that echo at once, over a link that loses and reorders: many coroutines, two loops and timers ready together. */
    private fun echoes(order: TurnOrder) {
        val options: QuicClientOptions = coreTestOptions
        VirtualPair.with(options, network = { both { delay(0.milliseconds, jitter = 3.milliseconds) } }, order = order) { pair ->
            val server = pair.accept()
            repeat(STREAMS) {
                launch {
                    val stream = server.acceptStream()
                    stream.read(WITHIN) { bytes -> stream.writeFully(bytes, WITHIN) }
                }
            }
            val asked =
                List(STREAMS) { n ->
                    launch {
                        val stream = pair.client.connection.openStream()
                        val request = BufferFactory.Default.allocate(BYTES.bytes)
                        repeat(BYTES) { request.writeByte((it + n).toByte()) }
                        request.resetForRead()
                        stream.writeFully(request, WITHIN)
                        stream.read(WITHIN) { bytes -> assertEquals(n.toByte(), bytes.readByte()) }
                    }
                }
            pair.runUntil { asked.all { it.isCompleted } }
            pair.runFor(1.seconds)
        }
    }

    private fun recorded(order: TurnOrder): TapeData {
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        echoes(order)
        return TapeData.of(emptyMap(), TapeBook.take()).tapes().single()
    }

    private fun replays(order: TurnOrder) {
        val player = TapePlayer(recorded(order))
        TapeBook.mode = TapeMode.Replay(player)
        val ended = runCatching { echoes(order) }
        assertEquals("", player.divergence?.let { "DIFFERENT at call ${it.call}: ${it.text}" }.orEmpty())
        assertEquals("", player.unplayed())
        ended.getOrThrow()
    }

    @Test
    fun aPairInTheStatedOrderReplaysToItsLastCall() = replays(TurnOrder.Stated)

    @Test
    fun aPairInAnOrderDrawnFromASeedReplaysToItsLastCall() = replays(TurnOrder.Seeded(7L))

    @Test
    fun oneSeedIsOneOrderAndAnotherSeedAnother() {
        val turns = recorded(TurnOrder.Seeded(7L)).turns()
        assertEquals(turns, recorded(TurnOrder.Seeded(7L)).turns())
        assertNotEquals(turns, recorded(TurnOrder.Seeded(8L)).turns())
    }

    @Test
    fun theChoicesOfATapeMadeAgainFromTheirListGiveTheSameCalls() {
        val drawn = recorded(TurnOrder.Seeded(7L))
        assertEquals(drawn.order(), recorded(TurnOrder.Picked(drawn.turns())).order())
    }

    private companion object {
        const val STREAMS = 4
        const val BYTES = 600
        val WITHIN = 1.hours
    }
}
