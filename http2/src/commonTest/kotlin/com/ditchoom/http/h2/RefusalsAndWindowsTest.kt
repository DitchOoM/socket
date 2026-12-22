package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Method
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Refusals in one read, trailers on an ignored stream, a one-octet window: connection bounds that must not end a connection that did nothing wrong. */
class RefusalsAndWindowsTest {
    private fun repeated(
        count: Int,
        make: (Int) -> ByteArray,
    ): ByteArray = List(count, make).fold(ByteArray(0)) { a, b -> a + b }

    private fun full() = H2ServerSettings.Default.withProtocol(H2Settings.Default.withMaxConcurrentStreams(1))

    @Test
    fun moreRefusalsThanTheOwedBoundInOneReadAreWrittenOutAndTheConnectionStands() {
        val rig = ServerRig(settings = full(), handlers = Handlers.Run)
        rig.frames()
        // The one place is taken by a request that stays open; each of the 100 behind it is refused (REFUSED_STREAM) in one read.
        rig.feed(post(1) + repeated(100) { get(2 * it + 3, flags = 0) })
        val frames = ArrayList(rig.frames())
        assertEquals(-1L, rig.goAwayCode(frames), "$frames")
        val refused = frames.filter { it.type == RST_STREAM && it.int(0) == H2Code.RefusedStream.wire }.map { it.stream }
        assertEquals(List(100) { 2 * it + 3 }, refused.sorted(), "every refused stream was told")
    }

    @Test
    fun withTheOutletClosedReadingIsHeldAtTheOwedBoundInsteadOfFailing() {
        val rig = ServerRig(settings = full(), handlers = Handlers.Run, room = 0)
        val spun = runCatching { rig.feed(post(1) + repeated(100) { get(2 * it + 3, flags = 0) }) }.exceptionOrNull()
        // The harness gives up offering the held bytes again after 10 000 tries with no room: the machine held, it did not fail.
        assertTrue(spun == null || "Want.Hold" in spun.message.orEmpty(), spun?.message)
        assertTrue(rig.server.owedCount <= H2Server.OWED_RESETS, "owed ${rig.server.owedCount}")
        assertEquals(Want.Hold, rig.h.lastWant)
        assertTrue(!rig.h.hasRefused && !rig.h.isEnded, "the connection stands")
    }

    @Test
    fun trailersOnAStreamIgnoredAfterTheLastGoAwayAreIgnoredToo() {
        val rig = ServerRig(handlers = Handlers.Run)
        rig.frames()
        rig.server.close()
        val first = rig.frames()
        val ping = first.first { it.type == PING }
        rig.feed(frame(PING, ACK, 0, ping.payload))
        val second = rig.frames()
        assertEquals(0L, rig.goAwayLast(second), "the last GOAWAY: nothing was taken")
        // A request already on its way: its head, its content, its trailers. None of it is a handler's, none of it ends the connection.
        rig.feed(post(1) + data(1, "body") + headers(1, END_STREAM, literal("x-trailer", "1")))
        val frames = rig.frames()
        assertTrue(!rig.h.hasRefused, "$frames")
        assertTrue(frames.none { it.type == GOAWAY }, "no second error GOAWAY: $frames")
        assertTrue(rig.log.none { it.startsWith("request") }, "${rig.log}")
    }

    @Test
    fun aClientWithAOneOctetStreamWindowWritesNoZeroWindowUpdate() {
        val rig = Rig(settings = H2Settings.Default.withStreamWindow(1.bytes))
        rig.frames()
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(headers(1, 0, status200))
        val frames = rig.frames()
        assertTrue(
            frames.none {
                it.type == WINDOW_UPDATE && it.stream == 1 && it.int(0) == 0L
            },
            "RFC 9113 §6.9: an increment of 0 is an error: $frames",
        )
    }

    @Test
    fun aServerWithAOneOctetStreamWindowWritesNoZeroWindowUpdate() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withProtocol(H2Settings.Default.withStreamWindow(1.bytes)))
        rig.frames()
        rig.feed(post(1))
        val frames = rig.frames()
        assertTrue(frames.none { it.type == WINDOW_UPDATE && it.stream == 1 && it.int(0) == 0L }, "$frames")
    }
}
