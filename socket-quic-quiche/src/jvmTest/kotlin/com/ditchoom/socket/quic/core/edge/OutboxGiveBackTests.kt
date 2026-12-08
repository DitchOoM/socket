@file:OptIn(com.ditchoom.buffer.pool.RawPoolApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.network
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A send queue keeps its chunk while it is busy, and gives it back, wiped, once the sweep finds it idle: nothing sent
 * since the visit before, nothing waiting for quiche, and no sender inside. The test plays the loop, quiche and the sweep.
 */
class OutboxGiveBackTests {
    private val pool = CountedPool()
    private val host = TestOutboxHost(pool = EdgePool(pool.pool, IdleBuffers()))
    private val outbox = StreamOutbox(host, QuicStreamId(0), SenderGate())
    private val sent = ArrayList<Int>()

    @AfterTest
    fun letGo() = outbox.letGo()

    private fun takes(): Long = pool.pool.stats().let { it.poolHits + it.poolMisses }

    @Test
    fun aBusyQueueKeepsItsChunkAndTakesNoneAMessage() {
        send(100)
        assertEquals(1, pool.out())
        val before = takes()
        repeat(10) {
            loopSendsAll()
            send(50)
        }
        loopSendsAll()
        assertEquals(1, pool.out(), "the open chunk stays after quiche took every byte")
        assertEquals(before, takes(), "no chunk was taken for the messages that joined it")
        assertEquals(listOf(100) + List(10) { 50 }, sent)
    }

    @Test
    fun aFullChunkIsTheSpareAndTheStreamCyclesTwoChunksWithoutThePool() {
        val message = OUTBOX_LEAST_CHUNK / 8
        repeat(20) {
            repeat(8) { send(message) }
            loopSendsAll()
        }
        val before = takes()
        repeat(20) {
            repeat(8) { send(message) }
            loopSendsAll()
        }
        assertEquals(before, takes(), "chunks cycle in the stream after the first two")
    }

    @Test
    fun theSweepGivesTheChunkBackOnTheSecondVisitWithNothingSentBetween() {
        send(100)
        assertEquals(IdleVisit.Holding, outbox.visit(), "bytes were queued since the start")
        loopSendsAll()
        assertEquals(IdleVisit.Empty, outbox.visit(), "all sent, and nothing queued since the visit before")
        assertEquals(0, pool.out())
        send(5)
        loopSendsAll()
        assertEquals(listOf(100, 5), sent)
        assertEquals(1, pool.out(), "the next send took a chunk again")
    }

    @Test
    fun theSweepKeepsBytesQuicheHasNotTaken() {
        send(100)
        assertEquals(IdleVisit.Holding, outbox.visit())
        assertEquals(IdleVisit.Holding, outbox.visit(), "100 bytes wait")
        assertEquals(IdleVisit.Holding, outbox.visit())
        assertEquals(1, pool.out())
        loopSendsAll()
        assertEquals(listOf(100), sent)
    }

    @Test
    fun theChunkTheSweepGivesBackIsWipedAsFarAsItWasWritten() {
        send(100)
        loopSendsAll()
        outbox.visit()
        outbox.visit()
        assertEquals(0, pool.out())
        val again = pool.pool.acquireRaw(100)
        try {
            for (i in 0 until 100) assertEquals(0.toByte(), again.get(i), "byte $i of the chunk that went back")
        } finally {
            pool.pool.releaseRaw(again)
        }
    }

    @Test
    fun aSenderInsideKeepsTheChunkTheSweepFoundEmpty() {
        send(100)
        loopSendsAll()
        outbox.visit()
        assertSame(
            Queued.All,
            outbox.place(
                7,
                inside { assertEquals(IdleVisit.Holding, outbox.visit()) },
                WriteEnd.More,
            ),
        )
        assertEquals(1, pool.out(), "the chunk the sender was in")
        loopSendsAll()
        assertEquals(listOf(100, 4), sent)
    }

    @Test
    fun aSenderThatComesAfterTheSweepFindsNoChunkOpen() {
        send(100)
        loopSendsAll()
        outbox.visit()
        assertEquals(IdleVisit.Empty, outbox.visit())
        send(5)
        loopSendsAll()
        assertEquals(listOf(100, 5), sent)
        assertTrue(pool.out() <= 1)
    }

    @Test
    fun aResetInsideTheSendersCallGivesEveryChunkBackOnce() {
        send(100)
        outbox.place(7, inside { outbox.resetHere() }, WriteEnd.More)
        assertEquals(0, pool.out())
    }

    private fun send(length: Int) {
        val bytes: ReadBuffer =
            BufferFactory.network().allocate(length).apply {
                repeat(length) { writeByte((it + 1).toByte()) }
                resetForRead()
            }
        assertSame(Queued.All, outbox.queue(bytes, bytes.position(), WriteEnd.More))
    }

    private fun loopPicksUpTheFeed() {
        outbox.fed()
        host.handed.clear()
    }

    private fun loopSendsAll() {
        loopPicksUpTheFeed()
        assertEquals(GateEntry.In, outbox.loopEnters())
        while (true) {
            val length = outbox.headPiece()
            if (length == 0) break
            sent += length
            outbox.handed(length)
        }
        outbox.loopLeaves()
    }

    /** An encoder of four bytes that runs [during] while the sender is inside the queue. */
    private fun inside(during: () -> Unit) =
        object : Encoder<Int> {
            override fun encode(
                buffer: WriteBuffer,
                value: Int,
                context: EncodeContext,
            ) {
                buffer.writeInt(value)
                during()
            }

            override fun wireSize(
                value: Int,
                context: EncodeContext,
            ): WireSize = WireSize.exact(4)
        }
}
