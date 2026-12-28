package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A connection's CONNECTION_CLOSE is handed to the socket before the connection's end is recorded and before quiche is
 * freed: the batch that carries it leaves first, the end's bookkeeping after. Order is read from counts, never clocks:
 * every datagram quiche wrote is handed to the socket by the time quiche is freed, and no send of a quiche-written
 * datagram finds the connection already over.
 */
class CloseFirstOrderTests {
    /** Loops whose sockets lend callers lanes, so a close may be served and sent on the caller's own thread. */
    private val lanes = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = lanes.close()

    @Test
    fun theLoopHandsTheCloseToTheSocketBeforeTheEnd() = closeGoesFirst(Loops.Shared)

    @Test
    fun aCallerLaneHandsTheCloseToTheSocketBeforeTheEnd() = closeGoesFirst(lanes)

    private fun closeGoesFirst(loops: Loops) =
        recordedBlocking {
            skipOnMissingNativeLib(CloseFirstOrderTests::class) {
                withEchoServer(realClock) { port ->
                    val api = WriteCountingApi(platformQuicheApi())
                    val io = AtomicReference<HandCountingIo>()
                    val client = connectCore(realClock, port, loops = loops, api = api) { HandCountingIo(it, api).also(io::set) }
                    io.get().watch(client.conn)
                    val payload = Random(7).nextBytes(ECHO_BYTES)
                    withContext(Dispatchers.Default) {
                        assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo")
                        client.connection.close(QuicError.NoError)
                    }
                    assertTrue(api.freed.await(10, TimeUnit.SECONDS), "quiche is freed once the close is out")
                    val atFree = api.atFree.get()
                    assertEquals(
                        atFree.written,
                        atFree.handed,
                        "every datagram quiche wrote, the close last, was handed to the socket before quiche was freed: ${io.get().order}",
                    )
                    assertEquals(
                        0,
                        io.get().afterEnd.get(),
                        "no datagram quiche wrote was handed to the socket after the connection's end: ${io.get().order}",
                    )
                }
            }
        }

    private companion object {
        const val ECHO_BYTES = 1024
    }
}

/** What the counts stood at when quiche freed the connection. */
private class AtFree(
    val written: Int,
    val handed: Int,
)

/** Counts the datagrams quiche writes, and records, when quiche frees the connection, how many were handed by then. */
private class WriteCountingApi(
    private val real: QuicheApi,
) : QuicheApi by real {
    val written = AtomicInteger()
    val handed = AtomicInteger()
    val freed = CountDownLatch(1)
    val atFree = AtomicReference(AtFree(-1, -1))

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = real.connSend(conn, buf, bufLen, sendInfo).also { if (it > 0) written.incrementAndGet() }

    override fun connFree(conn: QuicheConn) {
        atFree.set(AtFree(written.get(), handed.get()))
        freed.countDown()
        real.connFree(conn)
    }
}

/**
 * Counts the datagrams the socket takes into [api]'s handed count, and the sends that carried a datagram quiche wrote
 * while the connection was already over ([afterEnd]): an answer from the linger's copy writes nothing in quiche, so it
 * is never counted as one.
 */
private class HandCountingIo(
    private val real: EndpointLinks,
    private val api: WriteCountingApi,
) : EndpointLinks by real {
    val afterEnd = AtomicInteger()
    val order = ConcurrentLinkedQueue<String>()
    private val conn = AtomicReference<Conn>()

    fun watch(watched: Conn) = conn.set(watched)

    override fun send(batch: SendBatch): BatchSent {
        val before = batch.pending
        if (before == 0) return real.send(batch)
        val over = conn.get()?.life() is Life.Over
        val unsent = api.written.get() - api.handed.get()
        val result = real.send(batch)
        val taken =
            when (result) {
                is BatchSent.All -> before
                is BatchSent.UpTo -> result.taken
                is BatchSent.Replaced -> result.taken
            }
        if (over && unsent > 0) afterEnd.incrementAndGet()
        api.handed.addAndGet(minOf(taken, maxOf(unsent, 0)))
        order.add("${if (over) "over" else "open"}: $taken of $before taken, $unsent unsent")
        return result
    }
}
