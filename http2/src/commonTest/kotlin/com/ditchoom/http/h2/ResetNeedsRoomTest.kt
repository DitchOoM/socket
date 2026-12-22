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
    /** Offers nothing until [armed], then throws: so the head is written first, and the failure comes at a moment the test chooses. */
    private class ThrowsWhenArmed : MessageContent {
        var armed = false

        override fun writeTo(out: ContentOutlet) {
            if (armed) throw IllegalStateException("the content failed")
        }
    }

    // One octet short of RST_STREAM's frame (9 octet header + 4 octet code).
    private val shortOfAReset = 12

    @Test
    fun aClientResetThatFoundNoRoomIsWrittenByTheNextFlushWithRoom() {
        val rig = Rig()
        rig.frames()
        val content = ThrowsWhenArmed()
        val (_, events) = rig.open(request(Method.Post, "/up", "host" to "h"), content)
        assertTrue(rig.frames().any { it.type == HEADERS }, "the head went out")
        content.armed = true
        rig.h.room(shortOfAReset)
        val first = rig.frames()
        assertEquals(-1L, rig.resetCode(first, 1), "no room for the reset yet: $first")
        assertIs<End.Threw>(events.end)
        rig.h.room(100)
        val second = rig.frames()
        assertEquals(H2Code.InternalError.wire.toLong(), rig.resetCode(second, 1), "the owed reset is written once there is room: $second")
    }

    @Test
    fun aServerResetThatFoundNoRoomIsWrittenByTheNextFlushWithRoom() {
        val rig = ServerRig()
        rig.frames()
        rig.feed(get(1))
        val content = ThrowsWhenArmed()
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(), content))
        assertTrue(rig.frames().any { it.type == HEADERS }, "the head went out")
        content.armed = true
        rig.h.room(shortOfAReset)
        val first = rig.frames()
        assertEquals(-1L, rig.resetCode(first, 1), "no room for the reset yet: $first")
        rig.h.room(100)
        val second = rig.frames()
        assertEquals(H2Code.InternalError.wire.toLong(), rig.resetCode(second, 1), "the owed reset is written once there is room: $second")
    }
}
