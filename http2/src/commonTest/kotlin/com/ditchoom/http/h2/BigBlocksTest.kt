package com.ditchoom.http.h2

import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A header block bigger than one frame, read across CONTINUATION frames, is taken up to what we advertise (SETTINGS_MAX_HEADER_LIST_SIZE,
 * 64 KiB by default), not up to one frame; a section over the list size is answered with 431 on its stream and the connection goes on.
 * The buffer that held it goes back to the factory once the block is decoded: an idle connection holds no more than before.
 */
class BigBlocksTest {
    private fun split(
        stream: Int,
        endStream: Int,
        block: ByteArray,
        piece: Int = 16_384,
    ): ByteArray {
        var out = ByteArray(0)
        var at = 0
        var first = true
        while (true) {
            val n = minOf(piece, block.size - at)
            val last = at + n == block.size
            out +=
                frame(
                    if (first) HEADERS else CONTINUATION,
                    (if (last) END_HEADERS else 0) or (if (first) endStream else 0),
                    stream,
                    block.copyOfRange(at, at + n),
                )
            at += n
            first = false
            if (last) return out
        }
    }

    private val value = "v".repeat(40_000)

    // A literal field without indexing, new name, raw strings: the length is a 7-bit prefixed integer (RFC 7541 §5.1), as `literal` has no room for.
    private fun long(
        name: String,
        value: String,
    ): ByteArray = bytes(0x00, name.length) + ascii(name) + length(value.length) + ascii(value)

    private fun length(n: Int): ByteArray {
        if (n < 127) return bytes(n)
        var out = bytes(127)
        var rest = n - 127
        while (rest >= 128) {
            out += bytes((rest and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        return out + bytes(rest)
    }

    @Test
    fun aResponseBlockOfFortyThousandOctetsIsReadWhereTheBufferHeldSixteenThousand() {
        val rig = Rig()
        rig.frames()
        val before = rig.client.link.block.capacity
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(split(1, END_STREAM, status200 + long("x-big", value)))
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "the connection stands")
        assertEquals("s head 200 [x-big=$value]", rig.log.first())
        assertEquals(before, rig.client.link.block.capacity, "the idle buffer is the one it was")
    }

    @Test
    fun aRequestBlockOfFortyThousandOctetsReachesTheHandler() {
        val rig = ServerRig()
        rig.frames()
        val before = rig.server.link.block.capacity
        rig.feed(split(1, END_STREAM, getBlock + long("x-big", value)))
        assertEquals(-1L, rig.goAwayCode(rig.frames()))
        assertEquals(listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), rig.log)
        assertEquals(before, rig.server.link.block.capacity, "the idle buffer is the one it was")
    }

    @Test
    fun aRequestSectionOverTheListSizeInSeveralFramesIsAnsweredWith431AndTheConnectionGoesOn() {
        val rig = ServerRig()
        rig.frames()
        // Three fields of 33 000 octets: 99 000 raw octets in seven frames, a list of about 99 100 over the 65 536 advertised.
        val big = long("x-a", "a".repeat(33_000)) + long("x-b", "b".repeat(33_000)) + long("x-c", "c".repeat(33_000))
        rig.feed(split(1, END_STREAM, getBlock + big))
        rig.feed(get(3))
        val frames = rig.frames()
        assertEquals(-1L, rig.goAwayCode(frames), "$frames")
        assertEquals(
            "431",
            rig
                .heads(frames)
                .first { it.first == 1 }
                .second
                .single { it.first == ":status" }
                .second,
        )
        assertTrue(rig.log.contains("request 3 GET /"), "${rig.log}")
        assertTrue(rig.log.none { it.startsWith("request 1 ") }, "${rig.log}")
    }
}
