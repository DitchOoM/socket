@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * The position of a written buffer is moved by [ChunkedSends], for every [WriteRoute] and on every way through it: a route that reads its
 * bytes in place, as HTTP/3's does, is not asked to move them, so it cannot forget to. The routes here never do.
 */
class WriteMovesThePositionTest {
    /** Reads what it is lent in place, and answers as [way] says. */
    private class InPlace(
        private val way: Way,
    ) : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        val sent = StringBuilder()

        private fun take(bytes: ReadBuffer) {
            for (at in bytes.position() until bytes.limit()) sent.append(bytes[at].toInt().toChar())
        }

        private fun take(buffers: List<ReadBuffer>) = buffers.forEach(::take)

        override fun now(bytes: ReadBuffer): Any = if (way == Way.AtOnce) take(bytes) else NotNow

        override fun atOnce(bytes: ReadBuffer): Any = if (way == Way.AtOnce) take(bytes) else NotNow

        override fun nowGroup(buffers: List<ReadBuffer>): Any = if (way == Way.AtOnce) take(buffers) else NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = gone { take(bytes) }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = gone { take(buffers) }

        private suspend fun gone(take: () -> Unit) {
            when (way) {
                Way.Fails -> throw Broken()
                Way.NeverReturns -> awaitCancellation()
                else -> take()
            }
        }
    }

    private enum class Way { AtOnce, Waiting, Fails, NeverReturns }

    private class Broken : Exception()

    private class Out(
        way: Way,
    ) : ByteOut {
        val route = InPlace(way)
        val sends = ChunkedSends(route, ThrownFailures { if (it is Broken) End.WeClosed(EndCode.None) else throw it })
        override val writePolicy: Deadline = Deadline.UntilClosed
        override val scopedSends: ScopedSends = sends
    }

    private fun text(value: String): PlatformBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    /** The bytes between the first and the last one of `[words]`: a write takes a window, never the rest of the buffer. */
    private fun window(): PlatformBuffer =
        text("[words]").also {
            it.position(1)
            it.setLimit(6)
        }

    @Test
    fun aWriteThatWentLeavesNothingBehindIt() =
        runTest {
            for (way in listOf(Way.AtOnce, Way.Waiting)) {
                for (policy in listOf(Deadline.UntilClosed, Deadline.Within(Duration.INFINITE))) {
                    val out = Out(way)
                    val bytes = window()
                    out.write(bytes, policy).fold({ }, { error("$it") })
                    assertEquals("words", out.route.sent.toString(), "$way, $policy")
                    assertEquals(6 to 6, bytes.position() to bytes.limit(), "$way, $policy: position and limit")
                }
            }
        }

    @Test
    fun aPortionThatWentLeavesNothingBehindIt() =
        runTest {
            for (way in listOf(Way.AtOnce, Way.Waiting)) {
                for (count in 1..3) {
                    val out = Out(way)
                    val buffers = List(count) { window() }
                    val cut = Portions().also { it.of(buffers) }.next()
                    out.sends.write(cut, { }, { error("$it") })
                    assertEquals("words".repeat(count), out.route.sent.toString(), "$way, $count buffers")
                    for (bytes in buffers) assertEquals(6 to 6, bytes.position() to bytes.limit(), "$way, $count buffers")
                }
            }
        }

    /** The route says itself how far a write got that did not end well; [ChunkedSends] claims nothing for it. */
    @Test
    fun aWriteThatFailedOrWasCancelledIsNotClaimedAsSent() =
        runTest {
            val refused = window()
            Out(Way.Fails).write(refused).fold({ error("it went") }, { })
            assertEquals(1 to 6, refused.position() to refused.limit())

            val left = window()
            val out = Out(Way.NeverReturns)
            launch(start = CoroutineStart.UNDISPATCHED) { out.write(left).fold({ }, { }) }.cancelAndJoin()
            assertEquals(1 to 6, left.position() to left.limit())
        }
}
