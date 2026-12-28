@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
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
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A connection that ends waits for every ask that is still with its link, also for one that was called off and goes on: only then are the
 * buffers their owners'. One thread plays a dispatcher with several, and picks the order.
 */
class EndWaitsForAsksTests {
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

    /** Sends both buffers in its first write. */
    private class Sends(
        private val first: PlatformBuffer,
        private val second: PlatformBuffer,
        private val back: () -> Unit,
    ) : MachineFactory,
        Machine {
        private var sent = false
        var onNextFlush: () -> Unit = {}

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
            if (sent) {
                onNextFlush()
            } else {
                sent = true
                out.link(byteSegmentsOfRun(first, RunRelease { back() }), Mark.None)
                out.link(byteSegmentsOfRun(second, RunRelease { back() }), Mark.None)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    /** Its write never ends. An ask takes until [mayGo], and a cancel does not stop it: a copy that another thread makes. */
    private class SlowToLetGo : ByteLink {
        val mayGo = CompletableDeferred<Unit>()
        var reads = 0

        override val info: LinkInfo get() = LinkInfo.ByteStream

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = awaitCancellation()

        override suspend fun write(
            portion: Portion,
            to: LinkWrites,
        ) = awaitCancellation()

        override suspend fun letGo(portion: Portion): LetGo {
            reads++
            withContext(NonCancellable) { mayGo.await() }
            reads--
            return LetGo.Now
        }

        override suspend fun finish(to: LinkWrites) = to.written()

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    private fun buffer() = BufferFactory.managed().allocate(SIZE.bytes).also { it.setLimit(SIZE) }

    @Test
    fun anAskThatWasCalledOffAndGoesOnIsWaitedForThoughAnotherCameAfterIt() {
        val pool = Pool()
        val link = SlowToLetGo()
        val first = buffer()
        val second = buffer()
        val readsAtEachReturn = ArrayList<Int>()
        val machine = Sends(first, second) { readsAtEachReturn += link.reads }
        val session = Session(machine, Limits.Default, Reconnect.Never)
        val run =
            CoroutineScope(pool + Job()).launch {
                drive(link, session.driven, VirtualClock(), Limits.Default, 4096.bytes, BufferFactory.managed())
            }
        pool.runAll()
        session.letGo(first)
        pool.runAll()
        assertEquals(1, link.reads, "the first ask is with the link")
        // The connection is called off while its lane has a turn, and the other owner asks in the same moment.
        machine.onNextFlush = {
            machine.onNextFlush = {}
            run.cancel()
            session.letGo(second)
        }
        session.laneWake.wake()
        pool.runAll()
        assertEquals(emptyList(), readsAtEachReturn, "buffers given back while the link has an ask")
        link.mayGo.complete(Unit)
        pool.runAll()
        assertEquals(listOf(0, 0), readsAtEachReturn, "both are their owners' again, and the link reads neither")
    }

    private companion object {
        /** More than the staging takes: linked, and not copied. */
        const val SIZE = 20_000
    }
}
