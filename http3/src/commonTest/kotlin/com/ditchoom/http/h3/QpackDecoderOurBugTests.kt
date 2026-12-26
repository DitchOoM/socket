package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A section the peer got wrong is the peer's QPACK_DECOMPRESSION_FAILED; something our own side threw while reading it is
 * not, and is rethrown as it is.
 */
class QpackDecoderOurBugTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aThrowThatIsNotAboutTheBytesIsRethrownAsItIsNeverThePeers() {
        val bug = IllegalStateException("a buffer read after it was released")
        val section = Planted(bytes(0x00, 0x00, 0xd1), bug) // an empty prefix, then :method GET (static 17)
        assertSame(bug, assertFailsWith<IllegalStateException> { QpackDecoder(0).read(section, null) })
    }

    @Test
    fun aSectionThePeerGotWrongIsQpackDecompressionFailed() {
        // A static reference past the table's 99 entries: the peer's bytes, so the peer's violation.
        val failed = assertFailsWith<Http3StreamException> { QpackDecoder(0).read(bytes(0x00, 0x00, 0xff, 0x45), null) }
        assertIs<Http3Violation.Qpack.QpackDecompressionFailed>(failed.violation)
    }

    private fun bytes(vararg b: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate(b.size.bytes)
        for (x in b) buffer.writeByte(x.toByte())
        buffer.resetForRead()
        return buffer
    }

    /** Bytes whose reads throw [bug]: what a use-after-release on our side looks like to the decoder. */
    private class Planted(
        inner: ReadBuffer,
        private val bug: Throwable,
    ) : ReadBuffer by inner {
        override fun readByte(): Byte = throw bug
    }
}
