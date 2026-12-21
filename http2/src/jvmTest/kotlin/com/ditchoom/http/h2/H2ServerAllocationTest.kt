@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The server lane allocates nothing per exchange once warm: a GET (request head decoded into the connection's arena, handed to the
 * handler, answered with a head, two content pieces and trailers) and a POST (head, two DATA frames kept as pieces, trailers, then the
 * answer), window updates both ways. Each round is measured alone; the smallest must be 0 B. Run it with
 * `-PallocTestJvmArgs=-XX:TieredStopAtLevel=1` too, so the gate cannot pass only through C2's escape analysis.
 */
class H2ServerAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val factory = BufferFactory.managed()
    private var sink = 0L
    private var current = H2Stream(1)

    private val head: ResponseHead =
        ResponseHead(
            Status.Ok,
            HttpVersion.Http2,
            FieldList(factory).also {
                it.add(FieldName("content-type"), "application/json")
                it.add(FieldName("content-length"), "16")
            },
        )
    private val trailers = FieldList(factory).also { it.add(FieldName("x-checksum"), "abc") }
    private val pieceA = ConstantBody(buffer(ascii("{\"name\":")))
    private val pieceB = ConstantBody(buffer(ascii("\"thing\"}")))

    private val content =
        object : ResponseContent {
            var next = 0

            override fun writeTo(out: ContentOutlet) {
                if (next == 0 && out.offer(pieceA)) next = 1
                if (next == 1 && out.offer(pieceB)) next = 2
                if (next == 2 && out.finish(trailers) == Put.Taken) next = 3
            }
        }

    private val events =
        object : RequestEvents {
            override fun piece(content: ByteSegments) {
                sink += content.size.inWholeBytes.toInt()
                content.close()
            }

            override fun contentEnded(
                end: End,
                trailers: Fields,
            ) {
                sink += trailers.size + 1
                content.next = 0
                check(server.respond(current, head, content) == H2Answer.Taken)
            }

            override fun ended(end: End) {
                sink += if (end is End.WeFinished) 1 else -1000
            }
        }

    private val server: H2Server =
        H2Server(H2ServerSettings.Default, factory) { request, stream ->
            sink += request.fields.size
            current = stream
            events
        }
    private val h = MachineHarness(server, VirtualClock(), 1 shl 20, 1 shl 20)
    private var stream = 1
    private lateinit var requests: Array<ReadBuffer>

    private fun credit() = frame(WINDOW_UPDATE, 0, 0, int32(200))

    private fun getRequest(id: Int) = buffer(get(id, END_STREAM, literal("x-request-id", "7f3c")) + credit())

    private fun postRequest(id: Int) =
        buffer(
            post(id, END_HEADERS, literal("content-type", "application/json")) +
                data(id, "{\"name\":") + data(id, "\"thing\"}") + headers(id, END_STREAM, literal("x-sum", "9")) + credit(),
        )

    private fun exchange() {
        for (k in 0 until 2) {
            val r = requests[stream]
            r.position(0)
            h.feed(r)
            h.flush()
            h.discardOutput()
            stream += 2
        }
    }

    @Test
    fun exchangesOnOneServerConnectionAllocateNothing() {
        val total = 2 * (1 + WARM_UP + ROUNDS) * PER_ROUND + 4
        requests =
            Array(2 * total + 2) { id ->
                if (id % 4 == 1) {
                    getRequest(id)
                } else if (id % 4 == 3) {
                    postRequest(id)
                } else {
                    buffer(ByteArray(0))
                }
            }
        h.room(Int.MAX_VALUE)
        h.feed(buffer(clientHello))
        h.discardOutput()
        val before = sink
        exchange()
        // GET: 4 fields + 1, answered; POST: 5 fields + 1 + 16 octets, 1 trailer + 1, answered.
        check(sink > before) { "the handler saw nothing: $server" }
        assertEquals(3, content.next)
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val start = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - start
            }
        assertEquals(0L, perRound.min(), "bytes per round of $PER_ROUND exchange pairs: ${perRound.toList()}")
        h.assertNothingKept()
    }

    private fun round() {
        repeat(PER_ROUND) {
            exchange()
            if (it % 64 == 0) h.room(Int.MAX_VALUE)
        }
    }

    private companion object {
        const val WARM_UP = 30
        const val ROUNDS = 8
        const val PER_ROUND = 500
    }
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
