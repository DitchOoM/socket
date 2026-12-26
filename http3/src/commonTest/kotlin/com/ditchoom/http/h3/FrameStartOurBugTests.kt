package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A frame the peer got wrong is H3_FRAME_ERROR; something our own side threw while decoding it is rethrown as it is. */
class FrameStartOurBugTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aThrowThatIsNotAboutTheBytesIsRethrownNeverAMalformedFrame() {
        val bug = IllegalStateException("a buffer read after it was released")
        // SETTINGS (type 4) with an empty payload: whole, so the frame codec reads it.
        val frame = Planted(bytes(0x04, 0x00), bug)
        assertSame(bug, assertFailsWith<IllegalStateException> { FrameStarts.decode(frame, DecodeContext.Empty) })
    }

    @Test
    fun aFrameThePeerGotWrongIsUnreadable() {
        // SETTINGS whose 2-byte payload is a setting id with its value cut off.
        val start = FrameStarts.decode(bytes(0x04, 0x01, 0x40), DecodeContext.Empty)
        val unreadable = assertIs<FrameStart.Unreadable>(start)
        assertIs<Http3Violation.Frame.MalformedFrame>(unreadable.failure.violation)
    }

    private fun bytes(vararg b: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate(b.size.bytes)
        for (x in b) buffer.writeByte(x.toByte())
        buffer.resetForRead()
        return buffer
    }

    /** Bytes whose reads throw [bug] once a frame codec moves through them: a use-after-release on our side. */
    private class Planted(
        inner: ReadBuffer,
        private val bug: Throwable,
    ) : ReadBuffer by inner {
        override fun readByte(): Byte = throw bug

        override fun position(newPosition: Int): Unit = throw bug
    }
}
