package com.ditchoom.io

import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.MemoryByteOut
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class CopyTests {
    @Test
    fun copyMovesEveryChunkInOrderAndCountsThem() =
        runTest {
            val from = MemoryByteIn()
            val to = MemoryByteOut()
            from.sends("alpha ")
            from.sends("beta ")
            from.sends("gamma")
            from.finish()
            assertEquals(16.bytes, copy(from, to).fold({ it }, { error("$it") }))
            assertEquals("alpha beta gamma", to.text)
        }

    @Test
    fun copyStopsAtTheLimitAndLeavesTheRestForTheNextRead() =
        runTest {
            val from = MemoryByteIn()
            val to = MemoryByteOut()
            from.sends("0123456789")
            from.finish()
            assertEquals(4.bytes, copy(from, to, Extent.Bytes(4.bytes)).fold({ it }, { error("$it") }))
            assertEquals("0123", to.text)
            assertEquals(6.bytes, copy(from, to).fold({ it }, { error("$it") }))
            assertEquals("0123456789", to.text)
        }

    @Test
    fun copyOfNothingIsZero() =
        runTest {
            val from = MemoryByteIn()
            from.finish()
            assertEquals(0.bytes, copy(from, MemoryByteOut()).fold({ it }, { error("$it") }))
        }

    @Test
    fun aSourceThatEndsOtherwiseIsAFailureWithThatEnd() =
        runTest {
            val from = MemoryByteIn()
            val to = MemoryByteOut()
            from.sends("part")
            from.endsWith(End.PeerReset(EndCode.None))
            val why = copy(from, to).fold({ error("a reset source copied $it") }, { it })
            assertIs<End.PeerReset>(why)
            assertEquals("part", to.text, "what arrived before the reset was sent on")
        }

    @Test
    fun aSinkThatBreaksFailsTheCopyWithItsFailure() =
        runTest {
            val from = MemoryByteIn()
            val to = MemoryByteOut()
            val lost = End.Lost(LossKind.Other)
            to.breaksAfter(5.bytes, lost)
            from.sends("0123456789")
            from.finish()
            assertSame(lost, copy(from, to).fold({ error("copied $it") }, { it }))
            assertEquals("01234", to.text)
        }

    @Test
    fun aSourceThatStaysSilentPastItsPolicyIsDeadlinePassedAndStaysUsable() =
        runTest {
            val from = MemoryByteIn(readPolicy = Deadline.Within(1.seconds))
            val to = MemoryByteOut()
            from.sends("a")
            assertIs<DeadlinePassed>(copy(from, to).fold({ error("copied $it") }, { it }))
            assertEquals("a", to.text)
            from.sends("b")
            from.finish()
            assertEquals(1.bytes, copy(from, to).fold({ it }, { error("$it") }))
            assertEquals("ab", to.text)
        }
}
