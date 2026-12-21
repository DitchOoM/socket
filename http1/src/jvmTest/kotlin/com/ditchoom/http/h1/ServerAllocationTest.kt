package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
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
 * One server connection carrying a keep-alive GET and a chunked POST, over and over, allocates nothing per exchange once
 * warm: the request head read in place, its content kept, its trailers a view, the response head written from a
 * FieldList with the connection's own lines added, its content linked and chunked, the exchanges in a ring made once.
 * Each round is measured alone; the smallest must be 0 B (a JIT compile request charges one round, a per-exchange
 * allocation every round). Run it with `-PallocTestJvmArgs=-XX:TieredStopAtLevel=1` too, so the gate cannot pass only
 * through C2's escape analysis.
 */
class ServerAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val factory = BufferFactory.managed()
    private var sink = 0L

    private fun fields(vararg pairs: Pair<String, String>): FieldList {
        val list = FieldList(factory)
        for ((n, v) in pairs) list.add(FieldName(n), v)
        return list
    }

    private val getRequest =
        wire(
            "GET /api/v1/items?page=2 HTTP/1.1\r\nHost: api.example.com\r\nUser-Agent: socket/5\r\nAccept: application/json\r\n" +
                "X-Request-Id: 7f3c\r\n\r\n",
        )
    private val postRequest =
        wire(
            "POST /api/v1/items HTTP/1.1\r\nHost: api.example.com\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n8\r\n{\"name\":\r\n8;ext=1\r\n\"thing\"}\r\n0\r\nX-Sum: 16\r\n\r\n",
        )

    private val okHead =
        ResponseHead(
            Status.Ok,
            HttpVersion.Http11,
            fields("date" to "Sun, 06 Dec 2026 10:00:00 GMT", "content-type" to "application/json", "content-length" to "13"),
        )
    private val createdHead = ResponseHead(Status.Created, HttpVersion.Http11, fields("content-type" to "application/json"))

    private val okBody = ConstantBody(wire("{\"items\":[1]}"))
    private val pieceA = ConstantBody(wire("{\"id\":"))
    private val pieceB = ConstantBody(wire("\"7\"}"))

    private val okContent =
        object : ResponseContent {
            var done = 0

            override fun writeTo(out: ContentOutlet) {
                if (done == 0 && out.offer(okBody)) done = 1
                if (done == 1 && out.finish(Fields.Empty) == Put.Taken) done = 2
            }
        }

    private val createdContent =
        object : ResponseContent {
            var next = 0

            override fun writeTo(out: ContentOutlet) {
                if (next == 0 && out.offer(pieceA)) next = 1
                if (next == 1 && out.offer(pieceB)) next = 2
                if (next == 2 && out.finish(Fields.Empty) == Put.Taken) next = 3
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
                sink += if (end is End.PeerFinished) trailers.size + 1 else -1000
            }

            override fun ended(end: End) {
                sink += if (end === End.WeFinished) 1 else -1000
            }
        }

    private lateinit var server: H1Server

    private val requests =
        Requests { request, exchange ->
            sink += request.fields.size
            if (request.method == Method.Get) {
                okContent.done = 0
                server.respond(exchange, okHead, okContent)
            } else {
                createdContent.next = 0
                server.respond(exchange, createdHead, createdContent)
            }
            events
        }

    private val h: MachineHarness

    init {
        server = H1Server(H1ServerSettings.Default, requests)
        h = MachineHarness(server)
    }

    private fun exchange() {
        getRequest.position(0)
        h.feed(getRequest)
        h.discardOutput()
        postRequest.position(0)
        h.feed(postRequest)
        h.discardOutput()
    }

    @Test
    fun exchangesOnOneConnectionAllocateNothing() {
        h.room(Int.MAX_VALUE)
        // Sanity: the work measured is the work described.
        getRequest.position(0)
        h.feed(getRequest)
        assertEquals(
            "HTTP/1.1 200 OK\r\ndate: Sun, 06 Dec 2026 10:00:00 GMT\r\ncontent-type: application/json\r\ncontent-length: 13\r\n\r\n" +
                "{\"items\":[1]}",
            h.written(),
        )
        postRequest.position(0)
        h.feed(postRequest)
        assertEquals(
            "HTTP/1.1 201 Created\r\ncontent-type: application/json\r\ntransfer-encoding: chunked\r\n\r\n" +
                "6\r\n{\"id\":\r\n4\r\n\"7\"}\r\n0\r\n\r\n",
            h.written(),
        )
        val before = sink
        exchange()
        // GET: 4 fields, content ended (0 trailers + 1), ended 1. POST: 3 fields, 16 content bytes, 1 trailer + 1, ended 1.
        assertEquals(4L + 1 + 1 + 3 + 16 + 2 + 1, sink - before)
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
