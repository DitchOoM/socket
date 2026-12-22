package com.ditchoom.http.h2

import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A request's list size by RFC 9113 section 6.5.2 (name, value and 32 for each field, the pseudo-fields included) is counted as the peer
 * counts it, so a peer's SETTINGS_MAX_HEADER_LIST_SIZE is neither passed nor refused for room that is not there.
 */
class RequestListSizeTest {
    // :method GET (42) + :scheme http (43) + :authority h (43) + :path /a (39).
    private val exact = 167L

    @Test
    fun aRequestThatIsExactlyTheListSizeThePeerAllowsIsWritten() {
        val rig = Rig(hello = settings(0x6 to exact) + settingsAck)
        rig.frames()
        rig.open(request(Method.Get, "/a", "host" to "h"))
        val heads = rig.frames().filter { it.type == HEADERS }
        assertEquals(1, heads.size, "the head went out")
    }

    @Test
    fun aRequestOneOctetOverIsRefused() {
        val rig = Rig(hello = settings(0x6 to exact - 1) + settingsAck)
        rig.frames()
        val (_, events) = rig.open(request(Method.Get, "/a", "host" to "h"))
        assertTrue(rig.frames().none { it.type == HEADERS }, "nothing was written")
        assertTrue(rig.log.any { it.contains("Overrun") || it.contains("ended") }, "${rig.log} $events")
    }
}
