package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.MachineHarness
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * One connection carrying exchange after exchange allocates nothing per exchange once warm: the request head written
 * from a FieldList, chunked request content linked, the response head read in place, its content kept, its trailers a
 * view, its end a value made once per connection. Each round is measured alone; the smallest must be 0 B (a JIT compile
 * request charges one round, a per-exchange allocation every round). Run it with `-PallocTestJvmArgs=-XX:TieredStopAtLevel=1`
 * too, so the gate cannot pass only through C2's escape analysis.
 */
class ClientAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val factory = BufferFactory.managed()
    private var sink = 0L

    private fun fields(vararg pairs: Pair<String, String>): FieldList {
        val list = FieldList(factory)
        for ((n, v) in pairs) list.add(FieldName(n), v)
        return list
    }

    private val get =
        RequestHead(
            Method.Get,
            RequestTarget("/api/v1/items?page=2"),
            HttpVersion.Http11,
            fields("host" to "api.example.com", "user-agent" to "socket/5", "accept" to "application/json", "x-request-id" to "7f3c"),
        )
    private val post =
        RequestHead(
            Method.Post,
            RequestTarget("/api/v1/items"),
            HttpVersion.Http11,
            fields(
                "host" to "api.example.com",
                "content-type" to "application/json",
            ),
        )

    private val lengthResponse =
        wire(
            "HTTP/1.1 200 OK\r\nDate: Sat, 05 Dec 2026 10:00:00 GMT\r\nContent-Type: application/json\r\nContent-Length: 13\r\n" +
                "Cache-Control: no-store\r\nX-Trace: 1\r\n\r\n{\"items\":[1]}",
        )
    private val chunkedResponse =
        wire("HTTP/1.1 201 Created\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n5;ext=1\r\npedia\r\n0\r\nX-Sum: 9\r\n\r\n")

    private val pieceA = ConstantBody(wire("{\"name\":"))
    private val pieceB = ConstantBody(wire("\"thing\"}"))

    private val content =
        object : MessageContent {
            var next = 0

            override fun writeTo(out: ContentOutlet) {
                if (next == 0 && out.offer(pieceA)) next = 1
                if (next == 1 && out.offer(pieceB)) next = 2
                if (next == 2 && out.finish(Fields.Empty) == Put.Taken) next = 3
            }
        }

    private val events =
        object : ResponseEvents<ReceivedResponse> {
            override fun head(response: ReceivedResponse) {
                sink += response.status.code + response.fields.size
            }

            override fun piece(content: ByteSegments) {
                sink += content.size.inWholeBytes.toInt()
                content.close()
            }

            override fun ended(
                end: End,
                trailers: Fields,
            ) {
                sink += if (end is End.PeerFinished) trailers.size + 1 else -1000
            }
        }

    private val client = H1Client(H1Settings.Default)
    private val h = MachineHarness(client)

    private fun exchange() {
        check(client.send(get, MessageContent.None, events) == Begun.Started)
        h.flush()
        h.discardOutput()
        lengthResponse.position(0)
        h.feed(lengthResponse)
        content.next = 0
        check(client.send(post, content, events) == Begun.Started)
        h.flush()
        h.discardOutput()
        chunkedResponse.position(0)
        h.feed(chunkedResponse)
    }

    @Test
    fun exchangesOnOneConnectionAllocateNothing() {
        h.room(Int.MAX_VALUE)
        // Sanity: the work measured is the work described.
        val before = sink
        exchange()
        assertEquals(200L + 5 + 13 + 1 + 201 + 1 + 9 + 1 + 1, sink - before)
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
        const val WARM_UP = 300
        const val ROUNDS = 8
        const val PER_ROUND = 1_000
    }
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
