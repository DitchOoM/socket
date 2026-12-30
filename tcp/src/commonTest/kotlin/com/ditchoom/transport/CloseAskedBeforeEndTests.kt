@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ThrownFailures
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.tcp.MemoryLink
import com.ditchoom.tcp.Tcp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/** The ask of a graceful close is told before the end, on a link whose background close can run at once. */
class CloseAskedBeforeEndTests {
    private class Four : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    /** A link that takes every write at once. */
    private object TakesAll : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        override fun now(bytes: ReadBuffer): Any = Unit

        override fun nowGroup(buffers: List<ReadBuffer>): Any = Unit

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            for (bytes in buffers) write(bytes, deadline)
        }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = Unit
    }

    private fun tcpFacts(recorder: Recorder<*>) = recorder.recording().of(Tcp).map { it.fact }

    @Test
    fun aCloseWithWritesOwedIsAskedBeforeTheEndEvenWhenTheBackgroundCloseRunsAtOnce() =
        runTest {
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            val link = MemoryLink()
            link.linkReads.observe(TransportConfig.Default.observe(Tcp.Info, recorder).watch, Where.Link("tcp#1"), Tcp)
            // The worker runs what the close launches at once, in the closing call.
            val sends = ChunkedSends(TakesAll, ThrownFailures { throw it }, worker = Dispatchers.Unconfined)
            // The flush stays queued on the caller's dispatcher: the write is owed when the close comes.
            sends.appendNow(Four(), 7, StandardTestDispatcher(testScheduler))
            var closed = false
            sends.closeGracefully(link.linkReads, Deadline.UntilClosed) {
                closed = true
                link.linkReads.close()
            }
            assertTrue(closed, "the background close ran inside the closing call")
            val facts = tcpFacts(recorder)
            val asked = facts.filterIsInstance<SocketCloseAsked>().single()
            assertEquals(CloseWaits.OwedWrites, asked.waits)
            val end = facts.indexOfFirst { it is Ended }
            assertTrue(end >= 0, "$facts")
            assertTrue(facts.indexOf(asked) < end, "the ask comes before the end: $facts")
        }

    @Test
    fun aCloseWithNothingOwedIsAskedOnceAndWaitsForNothing() =
        runTest {
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            val link = MemoryLink()
            link.linkReads.observe(TransportConfig.Default.observe(Tcp.Info, recorder).watch, Where.Link("tcp#2"), Tcp)
            val sends = ChunkedSends(TakesAll, ThrownFailures { throw it }, worker = Dispatchers.Unconfined)
            sends.closeGracefully(link.linkReads, Deadline.UntilClosed) { link.linkReads.close() }
            val facts = tcpFacts(recorder)
            assertEquals(CloseWaits.Nothing, facts.filterIsInstance<SocketCloseAsked>().single().waits)
            assertTrue(facts.indexOfFirst { it is SocketCloseAsked } < facts.indexOfFirst { it is Ended }, "$facts")
        }
}
