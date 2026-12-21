@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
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
 * One connection carrying stream after stream allocates nothing per exchange once warm: a GET's head HPACK-encoded from
 * a FieldList, its response decoded into the connection's arena and its content kept; a POST whose content is streamed
 * in two linked pieces then trailers, its response with trailers; window updates both ways; and the same with every
 * piece held past its stream's end, credited when released after it. Each round is measured
 * alone; the smallest must be 0 B. Run it with `-PallocTestJvmArgs=-XX:TieredStopAtLevel=1` too, so the gate cannot pass
 * only through C2's escape analysis.
 */
class H2AllocationTest {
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
            HttpVersion.Http2,
            fields("host" to "api.example.com", "user-agent" to "socket/5", "accept" to "application/json", "x-request-id" to "7f3c"),
        )
    private val post =
        RequestHead(
            Method.Post,
            RequestTarget("/api/v1/items"),
            HttpVersion.Http2,
            fields(
                "host" to "api.example.com",
                "content-type" to "application/json",
            ),
        )
    private val trailers = fields("x-checksum" to "abc")

    private val pieceA = ConstantBody(buffer(ascii("{\"name\":")))
    private val pieceB = ConstantBody(buffer(ascii("\"thing\"}")))

    private val content =
        object : MessageContent {
            var next = 0

            override fun writeTo(out: ContentOutlet) {
                if (next == 0 && out.offer(pieceA)) next = 1
                if (next == 1 && out.offer(pieceB)) next = 2
                if (next == 2 && out.finish(trailers) == Put.Taken) next = 3
            }
        }

    private val events =
        object : ResponseEvents<ReceivedHead> {
            override fun head(response: ReceivedHead) {
                sink += response.status.code + response.fields.size
            }

            override fun piece(content: ByteSegments) {
                sink += content.size.inWholeBytes.toInt()
                if (holdPieces) held[heldCount++] = handleOf(content) else content.close()
            }

            override fun ended(
                end: End,
                trailers: Fields,
            ) {
                sink += if (end is End.PeerFinished) trailers.size + 1 else -1000
            }
        }

    // When set, pieces are held past their stream's end and released after the response: the credit-on-release path.
    private var holdPieces = false

    // Raw handles: an array of the value class would box each piece.
    private val held = LongArray(4)
    private var heldCount = 0

    private fun releaseHeld() {
        for (i in 0 until heldCount) {
            byteSegmentsOf(held[i]).close()
        }
        heldCount = 0
    }

    private val client = H2Client(H2Settings.Default, Scheme.Https, BufferFactory.managed())
    private val h = MachineHarness(client, VirtualClock(), 1 shl 20, 1 shl 20)
    private var stream = 1

    // The server's answer for [id]: a head whose content-type goes into the table (incremental indexing), content, and
    // for the POST trailers; plus the connection credit for the POST's 16 octets.
    private fun getResponse(id: Int) =
        buffer(
            headers(id, 0, status200, bytes(0x5F, 0x10) + ascii("application/json"), literal("x-trace", "1")) +
                data(id, "{\"items\":[1]}", END_STREAM),
        )

    private fun postResponse(id: Int) =
        buffer(
            headers(id, 0, status200) + data(id, "ok") + headers(id, END_STREAM, literal("x-sum", "9")) +
                frame(WINDOW_UPDATE, 0, 0, int32(16)),
        )

    // Responses are built per stream id ahead of the measured rounds.
    private lateinit var responses: Array<com.ditchoom.buffer.ReadBuffer>

    private fun exchange() {
        val opened = client.send(get, MessageContent.None, events).fold({ it.id }, { -1 }, { -2 })
        check(opened == stream) { "GET opened $opened, expected $stream: $client, verdict ${client.verdict(End.WeFinished)}" }
        h.flush()
        h.discardOutput()
        val g = responses[stream]
        g.position(0)
        h.feed(g)
        releaseHeld()
        stream += 2
        content.next = 0
        check(client.send(post, content, events).fold({ it.id }, { -1 }, { -2 }) == stream)
        h.flush()
        h.discardOutput()
        val p = responses[stream]
        p.position(0)
        h.feed(p)
        releaseHeld()
        stream += 2
    }

    @Test
    fun exchangesOnOneConnectionAllocateNothing() = measure()

    @Test
    fun piecesHeldPastTheirStreamsEndAndReleasedLaterAllocateNothing() {
        holdPieces = true
        measure()
    }

    private fun measure() {
        val total = 2 * (1 + WARM_UP + ROUNDS) * PER_ROUND + 4
        responses =
            Array(2 * total + 2) { id ->
                if (id % 4 == 1) {
                    getResponse(id)
                } else if (id % 4 == 3) {
                    postResponse(id)
                } else {
                    buffer(ByteArray(0))
                }
            }
        h.room(Int.MAX_VALUE)
        h.feed(buffer(serverHello))
        h.discardOutput()
        val before = sink
        exchange()
        // GET: 200 + 2 fields, 13 octets, finished without trailers; POST: 200 + 0 fields, 2 octets, 1 trailer + 1.
        assertEquals(200L + 2 + 13 + 1 + 200 + 2 + 2, sink - before)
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
