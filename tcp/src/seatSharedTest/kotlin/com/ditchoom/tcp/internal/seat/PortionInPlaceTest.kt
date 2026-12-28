@file:OptIn(InternalIoApi::class, EngineApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentWrites
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A link looks at the segments of a write only in a step of it: while another coroutine has the step, the list may be half changed. */
class PortionInPlaceTest {
    private class CountsLooks : SeatedLink {
        var looks = 0
        override val linkSeat: TcpSeat get() = error("no seat here")
        override val linkClock: Clock get() = error("no clock here")

        override fun takesInPlace(buffer: ReadBuffer): Boolean {
            looks++
            return true
        }
    }

    private class Looks(
        val seated: CountsLooks,
    ) : ByteLink {
        override val info: LinkInfo get() = LinkInfo.ByteStream

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = Unit

        override suspend fun write(
            portion: Portion,
            to: LinkWrites,
        ) {
            assertTrue(portion.begin())
            assertFalse(seated.takesAllInPlace(portion))
            assertEquals(0, seated.looks, "looked at while another had the step")
            portion.rest()
            assertTrue(seated.takesAllInPlace(portion))
            assertEquals(1, seated.looks)
            to.written()
        }

        override suspend fun finish(to: LinkWrites) = Unit

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    @Test
    fun theSegmentsAreLookedAtInAStep() =
        runTest {
            val seated = CountsLooks()
            val bytes = BufferFactory.managed().allocate(4.bytes).also { it.setLimit(4) }
            LentWrites(Looks(seated)).writeAll(
                listOf(bytes),
                object : LinkWrites {
                    override fun written() = Unit

                    override fun ended(end: End) = Unit
                },
            )
            assertEquals(1, seated.looks)
        }
}
