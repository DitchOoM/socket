package com.ditchoom.http.h2

import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A stream's own failure (its content threw) owes RST_STREAM(INTERNAL_ERROR); when the outlet has less than the frame's 13 octets left
 * at that moment, the reset waits for the next flush with room, and the stream keeps its place until it is written.
 */
class ResetNeedsRoomTest {
    private class Throws : MessageContent {
        override fun writeTo(out: ContentOutlet): Unit = throw IllegalStateException("the content failed")
    }

    // One octet short of RST_STREAM's frame (9 octet header + 4 octet code).
    private val shortOfAReset = 12

    @Test
    fun aClientResetThatFoundNoRoomIsWrittenByTheNextFlushWithRoom() {
        val req = request(Method.Post, "/up", "host" to "h")
        val probe = Rig()
        probe.frames()
        probe.open(req, MessageContent { })
        val headBytes = probe.frames().single { it.type == HEADERS }.let { 9 + it.payload.size }

        val rig = Rig()
        rig.frames()
        val (_, events) = rig.open(req, Throws())
        rig.h.room(headBytes + shortOfAReset)
        val first = rig.frames()
        assertTrue(first.any { it.type == HEADERS }, "the head went out: $first")
        assertEquals(-1L, rig.resetCode(first, 1), "no room for the reset yet: $first")
        assertIs<End.Threw>(events.end)
        rig.h.room(100)
        val second = rig.frames()
        assertEquals(H2Code.InternalError.wire.toLong(), rig.resetCode(second, 1), "the owed reset is written once there is room: $second")
    }

    @Test
    fun aServerResetThatFoundNoRoomIsWrittenByTheNextFlushWithRoom() {
        val probe = ServerRig()
        probe.frames()
        probe.feed(get(1))
        probe.server.respond(H2Stream(1), responseHead(), MessageContent { })
        val headBytes = probe.frames().single { it.type == HEADERS }.let { 9 + it.payload.size }

        val rig = ServerRig()
        rig.frames()
        rig.feed(get(1))
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(), Throws()))
        rig.h.room(headBytes + shortOfAReset)
        val first = rig.frames()
        assertTrue(first.any { it.type == HEADERS }, "the head went out: $first")
        assertEquals(-1L, rig.resetCode(first, 1), "no room for the reset yet: $first")
        rig.h.room(100)
        val second = rig.frames()
        assertEquals(H2Code.InternalError.wire.toLong(), rig.resetCode(second, 1), "the owed reset is written once there is room: $second")
    }
}
