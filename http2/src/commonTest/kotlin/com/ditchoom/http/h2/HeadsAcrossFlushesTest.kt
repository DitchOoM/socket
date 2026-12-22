package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A header block bigger than one flush's room is written across flushes as HEADERS then CONTINUATION frames with nothing in
 * between (RFC 9113 §6.10), on virtual time with the room of each flush set by the test (the driver's staging buffer is 16 KiB).
 */
class HeadsAcrossFlushesTest {
    // Printable octets that Huffman coding does not shrink much: the block stays well above 16 KiB.
    private fun big(
        n: Int,
        seed: Int = 7,
    ): String {
        var x = seed
        return String(
            CharArray(n) {
                x = x * 1_103_515_245 + 12_345
                ('!'.code + ((x ushr 16) and 0x7FFF) % 90).toChar()
            },
        )
    }

    private fun Rig.flushes(
        room: Int,
        times: Int,
    ): List<Frame> {
        val all = ArrayList<Frame>()
        repeat(times) {
            h.room(room)
            all.addAll(parseFrames(h.writtenBytes()))
        }
        return all
    }

    private fun ServerRig.flushes(
        room: Int,
        times: Int,
    ): List<Frame> {
        val all = ArrayList<Frame>()
        repeat(times) {
            h.room(room)
            all.addAll(parseFrames(h.writtenBytes()))
        }
        return all
    }

    // The block of the head that starts at [from]: HEADERS then CONTINUATIONs of one stream up to END_HEADERS, nothing between.
    private fun block(
        frames: List<Frame>,
        from: Int,
    ): Pair<ByteArray, Int> {
        val first = frames[from]
        assertEquals(HEADERS, first.type, "$frames")
        var payload = first.payload
        var at = from
        var ended = first.flags and END_HEADERS != 0
        while (!ended) {
            at++
            val next = frames[at]
            assertEquals(CONTINUATION, next.type, "nothing but CONTINUATION may follow an open header block: $frames")
            assertEquals(first.stream, next.stream)
            payload += next.payload
            ended = next.flags and END_HEADERS != 0
        }
        return payload to at + 1
    }

    @Test
    fun aClientHeadOverTheRoomOfOneFlushGoesAsHeadersAndContinuationsAndTheNextRequestFollows() {
        val rig = Rig()
        rig.frames()
        val value = big(40_000)
        rig.open(request(Method.Get, "/a", "host" to "h", "x-big" to value), name = "a")
        rig.open(request(Method.Get, "/b", "host" to "h"), name = "b")
        val frames = rig.flushes(16 * 1024, 10)
        val (first, next) = block(frames, 0)
        assertTrue(frames.size > 3 && frames[1].type == CONTINUATION, "the head is in several frames: $frames")
        assertEquals(1, frames[0].stream)
        assertEquals(END_STREAM, frames[0].flags and END_STREAM)
        val (second, end) = block(frames, next)
        assertEquals(frames.size, end, "$frames")
        assertEquals(3, frames[next].stream)
        val fields = rig.blocks.fields(first)
        assertEquals(value, fields.first { it.first == "x-big" }.second)
        assertEquals(listOf(":method" to "GET", ":scheme" to "http", ":authority" to "h", ":path" to "/b"), rig.blocks.fields(second))
    }

    @Test
    fun aStreamResetWhileItsBlockIsHalfWrittenStillGetsTheWholeBlockSoTheTablesStayInStep() {
        val rig = Rig()
        rig.frames()
        val value = big(40_000, seed = 11)
        val (a, _) = rig.open(request(Method.Get, "/a", "host" to "h", "x-big" to value), name = "a")
        rig.open(request(Method.Get, "/b", "host" to "h", "x-other" to "same-value"), name = "b")
        val frames = ArrayList<Frame>()
        rig.h.room(16 * 1024)
        frames.addAll(parseFrames(rig.h.writtenBytes()))
        assertTrue(frames.none { it.flags and END_HEADERS != 0 }, "the block is half written: $frames")
        rig.client.cancel(a)
        frames.addAll(rig.flushes(16 * 1024, 10))
        val (first, next) = block(frames, 0)
        assertEquals(
            value,
            rig.blocks
                .fields(first)
                .first { it.first == "x-big" }
                .second,
        )
        // The reset follows the block's end; the next head decodes against the table the first one left.
        val rest = frames.drop(next)
        assertEquals(RST_STREAM, rest.first { it.stream == 1 }.type, "$rest")
        val second = rest.first { it.type == HEADERS && it.stream == 3 }
        assertTrue(
            rest.indexOf(second) >
                rest.indexOfFirst {
                    it.type == RST_STREAM
                },
            "no frame of the reset stream or any other came inside the block",
        )
        assertEquals(
            "same-value",
            rig.blocks
                .fields(second.payload)
                .first { it.first == "x-other" }
                .second,
        )
    }

    @Test
    fun aHeadOverThePeersListSizeEndsThatRequestAloneAndTheNextOneGoesOut() {
        val rig = Rig(hello = settings(0x6 to 1000L) + settingsAck)
        rig.frames()
        val (_, a) = rig.open(request(Method.Get, "/a", "host" to "h", "x-big" to big(3000)), name = "a")
        rig.open(request(Method.Get, "/b", "host" to "h"), name = "b")
        val frames = rig.frames()
        assertEquals(listOf(3), frames.filter { it.type == HEADERS }.map { it.stream }, "$frames")
        assertEquals(1, a.ended)
        val end = a.end
        assertIs<End.Overrun>(end)
        assertEquals(1000L, end.bound)
        assertTrue(frames.none { it.type == GOAWAY || it.type == RST_STREAM }, "$frames")
    }

    @Test
    fun aHeadOverOurOwnBoundEndsThatRequestAlone() {
        val rig = Rig()
        rig.frames()
        val (_, a) = rig.open(request(Method.Get, "/a", "host" to "h", "x-big" to big(70_000)), name = "a")
        rig.open(request(Method.Get, "/b", "host" to "h"), name = "b")
        val frames = rig.frames()
        assertEquals(listOf(3), frames.filter { it.type == HEADERS }.map { it.stream }, "$frames")
        assertIs<End.Overrun>(a.end)
    }

    @Test
    fun clientTrailersOverTheRoomOfOneFlushGoAsHeadersAndContinuations() {
        val rig = Rig()
        rig.frames()
        val value = big(40_000, seed = 3)
        rig.open(
            request(Method.Post, "/u", "host" to "h"),
            Scripted(listOf("abc"), fieldsOf("x-trailer" to value)),
        )
        val frames = rig.flushes(16 * 1024, 10)
        assertEquals(HEADERS, frames[0].type)
        assertEquals(DATA, frames[1].type)
        val (trailers, end) = block(frames, 2)
        assertEquals(frames.size, end, "$frames")
        assertEquals(END_STREAM, frames[2].flags and END_STREAM)
        assertEquals(
            value,
            rig.blocks
                .fields(frames[0].payload)
                .let { rig.blocks.fields(trailers) }
                .first()
                .second,
        )
    }

    @Test
    fun aServerHeadOverTheRoomOfOneFlushGoesAsHeadersAndContinuations() {
        val rig = ServerRig()
        rig.frames()
        rig.feed(get(1))
        rig.frames()
        val value = big(40_000, seed = 5)
        check(rig.server.respond(H2Stream(1), responseHead(Status.Ok, "x-big" to value), MessageContent.None) == H2Answer.Taken)
        val frames = rig.flushes(16 * 1024, 10)
        val (payload, end) = block(frames, 0)
        assertEquals(frames.size, end, "$frames")
        assertEquals(END_STREAM, frames[0].flags and END_STREAM)
        val reader = BlockReader()
        assertEquals(value, reader.fields(payload).first { it.first == "x-big" }.second)
    }

    @Test
    fun aServerHeadOverThePeersListSizeResetsThatStreamAlone() {
        val rig = ServerRig(hello = ascii(PREFACE) + settings(0x6 to 500L) + settingsAck)
        rig.frames()
        rig.feed(get(1))
        rig.feed(get(3))
        rig.frames()
        check(rig.server.respond(H2Stream(1), responseHead(Status.Ok, "x-big" to big(2000)), MessageContent.None) == H2Answer.Taken)
        check(rig.server.respond(H2Stream(3), responseHead(Status.Ok), MessageContent.None) == H2Answer.Taken)
        val frames = rig.frames()
        assertEquals(H2Code.InternalError.wire, rig.resetCode(frames, 1), "$frames")
        assertTrue(frames.none { it.type == GOAWAY }, "$frames")
        assertTrue(frames.any { it.type == HEADERS && it.stream == 3 }, "$frames")
        assertTrue(rig.log.any { it.startsWith("ended 1 ") && "Overrun" in it }, "${rig.log}")
    }

    @Test
    fun serverTrailersOverTheRoomOfOneFlushGoAsHeadersAndContinuations() {
        val rig = ServerRig()
        rig.frames()
        rig.feed(get(1))
        rig.frames()
        val value = big(40_000, seed = 9)
        check(
            rig.server.respond(H2Stream(1), responseHead(Status.Ok), Once("ok", fieldsOf("x-trailer" to value))) == H2Answer.Taken,
        )
        val frames = rig.flushes(16 * 1024, 10)
        val trailerAt = frames.indexOfLast { it.type == HEADERS }
        val (payload, end) = block(frames, trailerAt)
        assertEquals(frames.size, end, "$frames")
        assertEquals(END_STREAM, frames[trailerAt].flags and END_STREAM)
        val reader = BlockReader()
        reader.fields(frames.first { it.type == HEADERS }.payload)
        assertEquals(value, reader.fields(payload).single().second)
    }

    @Suppress("unused")
    private val unused = 1.bytes
}
