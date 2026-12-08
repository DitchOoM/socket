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
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** A send queue's chunk goes back once quiche took all of it, never under a sender that has it. The test plays the loop and quiche. */
class OutboxGiveBackTests {
    private val pool = CountedPool()
    private val host = TestOutboxHost(pool = EdgePool(pool.pool, IdleBuffers()))
    private val outbox = StreamOutbox(host, QuicStreamId(0), SenderGate())
    private val sent = ArrayList<Int>()

    @AfterTest
    fun letGo() = outbox.letGo()

    @Test
    fun aQueueAllSentHoldsNothingAndTheNextSendTakesASmallChunk() {
        send(100)
        assertEquals(1, pool.out())
        assertEquals(OUTBOX_LEAST_CHUNK, outbox.openRoom() + 100, "the chunk a 100 B send takes")
        loopSendsAll()
        assertEquals(0, pool.out())
        send(50)
        loopSendsAll()
        assertEquals(listOf(100, 50), sent)
        assertEquals(0, pool.out())
    }

    @Test
    fun aBusyQueueTakesLargerChunks() {
        repeat(OUTBOX_CAPACITY / 100) { send(100) }
        assertEquals(true, pool.out() <= 12, "${pool.out()} chunks for a full queue of small sends")
        loopSendsAll()
        assertEquals(0, pool.out())
    }

    @Test
    fun aSenderInsideKeepsTheChunkTheLoopFoundEmpty() {
        send(100)
        host.handed.clear()
        assertSame(Queued.All, outbox.place(7, inside { loopSendsAll() }, WriteEnd.More))
        assertEquals(1, pool.out(), "the value's chunk")
        loopSendsAll()
        assertEquals(listOf(100, 4), sent)
        assertEquals(0, pool.out())
    }

    @Test
    fun aSenderThatQueuesNothingHandsTheLoopTheChunkItFoundEmptyUnderIt() {
        send(100)
        loopPicksUpTheFeed()
        assertFailsWith<Refuses> {
            outbox.place(
                7,
                inside {
                    loopSendsAll()
                    throw Refuses()
                },
                WriteEnd.More,
            )
        }
        assertEquals(1, pool.out(), "the loop left the sender's chunk")
        assertEquals(1, host.handed.size, "the sender asked the loop to look again")
        loopSendsAll()
        assertEquals(0, pool.out())
        send(5)
        loopSendsAll()
        assertEquals(listOf(100, 5), sent)
    }

    @Test
    fun aResetInsideTheSendersCallGivesEveryChunkBackOnce() {
        send(100)
        outbox.place(7, inside { outbox.resetHere() }, WriteEnd.More)
        assertEquals(0, pool.out())
    }

    private class Refuses : RuntimeException()

    private fun send(length: Int) {
        val bytes: ReadBuffer =
            BufferFactory.network().allocate(length).apply {
                repeat(length) { writeByte(it.toByte()) }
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
