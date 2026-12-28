@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A write is under way from its grant, not from the moment its writer begins on it: on a dispatcher with several threads an owner's ask may be
 * looked at before the writer had its first step. One thread plays such a dispatcher here, and picks the order.
 */
class GrantedWriteNotBegunTests {
    private class Pool : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private class Tunnel(
        val pipe: TunnelPipe,
        val told: (Failure) -> Unit,
    ) : MachineFactory,
        Machine {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = this

        override fun verdict(end: Failure): Failure = end

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val lent = pipe.takeOutbound()
            if (lent > TunnelPipe.NONE) assertEquals(Put.Taken, out.link(byteSegmentsOf(lent), Mark.None))
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = told(end)
    }

    /** Takes what it is given at once, and answers [letsGo]. */
    private class Sink(
        val letsGo: LetGo,
    ) : ByteLink {
        val got = StringBuilder()
        override val info: LinkInfo get() = LinkInfo.ByteStream

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = awaitCancellation()

        override suspend fun write(
            portion: Portion,
            to: LinkWrites,
        ) {
            for (b in portion.segments) while (b.hasRemaining()) got.append(b.readByte().toInt().toChar())
            to.written()
        }

        override suspend fun letGo(portion: Portion): LetGo = letsGo

        override suspend fun finish(to: LinkWrites) = to.written()

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    /** Has memory until [isEmpty]. */
    private class RunsOut : BufferFactory by BufferFactory.managed() {
        var isEmpty = false

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (isEmpty) throw NoMemory()
            return BufferFactory.managed().allocate(size, byteOrder)
        }
    }

    private class NoMemory : RuntimeException("no memory for a copy")

    /**
     * The connection ends, and says why, to its machine too, from which every other stream on it hears. The owner has its buffer back only
     * then, and none of its later bytes went.
     */
    @Test
    fun withNoMemoryForTheCopyTheConnectionEndsAndNothingStrangeGoes() {
        val memory = RunsOut()
        var ended: Throwable? = null
        val told = ArrayList<Failure>()
        val got = goes(askedFirst = true, memory, told::add) { ended = it }
        assertEquals(0, got.count { it == 'Z' }, "bytes put into the buffer after it came back")
        assertIs<NoMemory>(ended)
        assertIs<NoMemory>(assertIs<End.Threw>(told.single(), "no end in order").cause)
    }

    private fun goes(
        askedFirst: Boolean,
        memory: RunsOut = RunsOut(),
        told: (Failure) -> Unit = {},
        ends: (Throwable) -> Unit = Rethrows,
    ): String {
        val pool = Pool()
        val scope = CoroutineScope(pool + Job())
        val pipe = TunnelPipe(BufferFactory.managed(), VirtualClock(), SIZE)
        val session = Session(Tunnel(pipe, told), Limits.Default, Reconnect.Never)
        val link = Sink(LetGo.WithTheWrite)
        pipe.wakeWith(session.laneWake)
        pipe.endWith(
            object : StreamEnder {
                override fun closed() = Unit

                override fun aborted() = Unit

                override fun letGo(lent: ReadBuffer) = session.letGo(lent)
            },
        )
        scope.launch {
            try {
                drive(link, session.driven, VirtualClock(), Limits.Default, 4096.bytes, memory)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (thrown: Throwable) {
                ends(thrown)
            }
        }
        pool.runAll()
        val bytes = BufferFactory.managed().allocate(SIZE.bytes)
        bytes.fill('a')
        var back = false
        val writer =
            CoroutineScope(Dispatchers.Unconfined + Job()).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val now = pipe.writeNow(bytes)
                    check(now !== Unit)
                    pipe.lentWrite(bytes)
                } finally {
                    back = true
                    bytes.fill('Z')
                }
            }
        // The lane frames the piece and hands the write to the writer, which has not run yet.
        pool.tasks.removeFirst().run()
        writer.cancel()
        memory.isEmpty = ends !== Rethrows
        if (askedFirst) {
            // The oldest task is the writer's first step; whatever comes after it runs before it.
            while (pool.tasks.size > 1) pool.tasks.removeLast().run()
            assertEquals(!memory.isEmpty, back, "the owner has its buffer back without the writer")
        }
        pool.runAll()
        assertTrue(back, "the owner has its buffer back")
        scope.cancel()
        pool.runAll()
        return link.got.toString()
    }

    private fun PlatformBuffer.fill(c: Char) {
        resetForWrite()
        repeat(capacity) { writeByte(c.code.toByte()) }
        resetForRead()
    }

    @Test
    fun aBufferWantedBackAsTheWriterBeginsGoesOutAsItWasLent() = assertEquals("a".repeat(SIZE), goes(askedFirst = false))

    @Test
    fun aBufferWantedBackBeforeTheWriterBeganGoesOutAsItWasLent() = assertEquals("a".repeat(SIZE), goes(askedFirst = true))

    private object Rethrows : (Throwable) -> Unit {
        override fun invoke(thrown: Throwable) = throw thrown
    }

    private companion object {
        /** More than the staging takes: linked, and not copied. */
        const val SIZE = 20_000
    }
}
