@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.http.InternalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The connection core ([H2Link]) in its server role, with no streams above it: RFC 9113 section 3.4 reads the client's
 * connection preface (the 24-octet magic, then SETTINGS) first and writes our SETTINGS first, with no magic of its own.
 * The client role's side of the same core is every other test in this package.
 */
class H2LinkRoleTest {
    private class Rig(
        role: H2Role,
    ) {
        val link = H2Link(role, H2Settings.Default, BufferFactory.managed(), HttpWatch.Off, NoStreams)
        val h =
            MachineHarness(
                object : Machine {
                    override fun onBytes(
                        input: Inlet,
                        mark: Mark,
                        now: Nanos,
                    ): Want = link.onBytes(input, mark, now)

                    override fun onFlush(
                        out: Outlet,
                        now: Nanos,
                    ): Next = link.onFlush(out, now)

                    override fun onEnd(
                        end: Failure,
                        now: Nanos,
                    ) = link.onEnd(end, now)
                },
                VirtualClock(),
                1 shl 20,
                1 shl 20,
            )

        init {
            h.room(1 shl 16)
        }

        fun feed(b: ByteArray) = h.feed(buffer(b))

        fun frames(): List<Frame> {
            h.flush()
            return parseFrames(h.writtenBytes())
        }
    }

    @Test
    fun aServerWritesItsSettingsFirstWithNoMagic() {
        val rig = Rig(H2Role.Server)
        val first = rig.h.writtenBytes()
        val head = ByteArray(minOf(PREFACE.length, first.remaining())) { first.readByte() }
        assertFalse(head.decodeToString() == PREFACE, "a server writes no connection preface magic")
        val frames = parseFrames(buffer(head + ByteArray(first.remaining()) { first.readByte() }))
        assertEquals(SETTINGS, frames.first().type)
        assertEquals(0, frames.first().flags and ACK, "our SETTINGS, not an acknowledgement")
    }

    @Test
    fun aServerReadsTheMagicThenTheClientsSettingsAndAcknowledgesThem() {
        val rig = Rig(H2Role.Server)
        rig.h.discardOutput()
        rig.feed(ascii(PREFACE) + settings(0x3 to 10L))
        val frames = rig.frames()
        assertTrue(frames.any { it.type == SETTINGS && it.flags == ACK }, "the client's SETTINGS are acknowledged: $frames")
        assertEquals(-1L, goAway(frames), "no GOAWAY: $frames")
    }

    @Test
    fun theMagicMayArriveInPieces() {
        val rig = Rig(H2Role.Server)
        rig.h.discardOutput()
        val all = ascii(PREFACE) + settings()
        for (i in all.indices step 5) rig.feed(all.copyOfRange(i, minOf(all.size, i + 5)))
        val frames = rig.frames()
        assertTrue(frames.any { it.type == SETTINGS && it.flags == ACK }, "split in fives: $frames")
        assertEquals(-1L, goAway(frames))
    }

    @Test
    fun aClientThatDoesNotLeadWithTheMagicIsToldProtocolError() {
        // §3.4: not the magic (here an HTTP/1.1 request, the usual mistake) is a connection error.
        val rig = Rig(H2Role.Server)
        rig.h.discardOutput()
        rig.feed(ascii("GET / HTTP/1.1\r\nHost: example\r\n\r\n"))
        val frames = rig.frames()
        assertEquals(H2Code.ProtocolError.wire, goAway(frames), "GOAWAY(PROTOCOL_ERROR): $frames")
    }

    @Test
    fun aClientsFirstFrameThatIsNotSettingsFailsAfterTheMagic() {
        val rig = Rig(H2Role.Server)
        rig.h.discardOutput()
        rig.feed(ascii(PREFACE) + frame(PING, 0, 0, ByteArray(8)))
        assertEquals(H2Code.ProtocolError.wire, goAway(rig.frames()))
    }

    @Test
    fun aClientRoleReadsNoMagic() {
        // The same bytes a server needs are a frame header to a client: its first frame must be SETTINGS.
        val rig = Rig(H2Role.Client)
        rig.h.discardOutput()
        rig.feed(settings() + settingsAck)
        assertEquals(-1L, goAway(rig.frames()))
    }

    private fun goAway(frames: List<Frame>): Long = frames.firstOrNull { it.type == GOAWAY }?.int(4) ?: -1

    private object NoStreams : H2Streams {
        override fun isIdle(stream: Int) = false

        override fun headersStart(stream: Int) = H2Link.STEP_ON

        override fun block(
            b: com.ditchoom.buffer.ReadBuffer,
            from: Int,
            to: Int,
            stream: Int,
            flags: Int,
        ) = H2Link.STEP_ON

        override fun dataStart(
            stream: Int,
            length: Int,
            padded: Boolean,
            pad: Int,
        ) = H2Link.STEP_ON

        override fun dataBytes(
            input: Inlet,
            n: Int,
        ) = H2Link.DATA_TAKEN

        override fun dataEnd(flags: Int) = H2Link.STEP_ON

        override fun frame(
            b: com.ditchoom.buffer.ReadBuffer,
            type: Int,
            flags: Int,
            stream: Int,
            start: Int,
            end: Int,
        ) = H2Link.STEP_ON

        override fun windowUpdate(
            stream: Int,
            increment: Long,
        ) = H2Link.STEP_ON

        override fun shiftSendWindows(delta: Long) = H2Link.STEP_ON

        override fun goAwayCut(last: Int) = 0

        override fun collectCredit() = Unit

        override fun writeControl(out: Outlet) = true

        override fun writeStreams(out: Outlet) = Unit

        override fun active() = 0

        override fun endAll(end: End) = Unit

        override fun lastStreamId() = 0
    }
}
