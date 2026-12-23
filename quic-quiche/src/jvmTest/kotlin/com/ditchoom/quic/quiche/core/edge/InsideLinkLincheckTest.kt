@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.sched.NextPass
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.thenSteps
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

/**
 * A stream's link from its asking to its end, over a real [LinkedStream], [InsideLink], [InsideLane] and [StreamTable]: its pump reads
 * until the stream is over, sends once and finishes, while the connection takes turns, the peer's bytes and end come, the owner cuts
 * the stream from another thread, and the connection ends. The audit: every call of the pump is answered once, no two of its steps
 * run at a time or off the connection, the pump always comes to its end, and a cut is never lost.
 */
class InsideLinkLincheckTest {
    private val inbox = WorkInbox<ConnWork, ConnEnd>()
    private val port = ConcurrentLinkedQueue<ConnWork>()
    private val endpoint = ConcurrentLinkedQueue<Runnable>()

    @Volatile private var place = StepPlace.Inside

    @Volatile private var pass = 0L

    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table = StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, DRAINS, EarlyCopy.Off, SendBook())
    private val lane =
        InsideLane(
            object : LaneHost {
                override fun handToLoop(work: LaneWork) = push(work)

                override fun inNextPass(work: LaneWork) = NextPass { port.add(work) }

                override fun pass(): Long = pass

                override fun place(): StepPlace = place

                override fun afterEnd(steps: Runnable) {
                    endpoint.add(steps)
                }

                override fun stepsTook(nanos: Long) = Unit

                override fun nowNanos(): Long = 0L

                override val turnNanos: Long get() = 1L
            },
        )

    private val linked =
        LinkedStream(
            object : LinkHost {
                override val bufferFactory: BufferFactory get() = error("the pump's memory has an address")
                override val codes: QuicAbortCodes = QuicAbortCodes.Default

                override fun submit(
                    work: ConnWork,
                    context: CoroutineContext,
                ) = push(work)

                override fun handToLoop(work: ConnWork) = push(work)

                override fun laneOn(table: StreamTable): InsideLane = lane.also { table.runSteps(it) }

                override fun endNow(): End = publicEndOf(ConnEnd.Released).asEnd()

                override fun keptOf(stream: QuicStreamId): StreamBytes = NothingKept

                override fun letGo(stream: QuicStreamId) = Unit
            },
            STREAM,
        )

    // ---- the audit ----
    private val broken = ConcurrentLinkedQueue<String>()
    private val running = AtomicInteger()
    private val finished = AtomicInteger()
    private val asked = AtomicInteger()
    private val told = AtomicInteger()

    @Volatile private var started = false

    @Volatile private var cutAsked = false

    private object NothingKept : StreamBytes {
        override fun take(
            address: Long,
            room: Int,
        ) = StreamRecvStep.Gone
    }

    private fun push(work: ConnWork) {
        when (val pushed = inbox.push(work)) {
            is Shut<ConnEnd> -> work.gone(pushed.end)
            is Pushed.Open -> Unit
        }
    }

    private fun did(work: ConnWork) {
        when (work) {
            is LaneWork -> work.inTurn()
            is LinkWork -> work.on(table)
            else -> error("no other work")
        }
    }

    private inner class Pump :
        LinkReads,
        LinkWrites,
        ReadRoom {
        private var over = false

        override fun take(): WriteBuffer = INTO.apply { resetForWrite() }

        override fun bytes(count: Int) = answered()

        override fun written() = answered()

        override fun finished() {
            over = true
            answered()
        }

        override fun ended(end: End) {
            over = true
            answered()
        }

        private fun answered() {
            told.incrementAndGet()
        }

        private suspend inline fun call(made: () -> Unit) {
            asked.incrementAndGet()
            if (running.getAndIncrement() != 0) broken.add("two steps of the pump at a time")
            running.decrementAndGet()
            made()
            if (told.get() != asked.get()) broken.add("${asked.get()} calls and ${told.get()} answers")
        }

        suspend fun runs(link: ByteLink) {
            call { link.writeAll(ONE_BYTE, this) }
            while (!over) call { link.read(this, this) }
            call { link.finish(this) }
        }
    }

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun link() {
        started = true
        val body: suspend () -> Unit = { linked.run { Pump().runs(it) } }
        body.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.exceptionOrNull()?.let { broken.add("the pump threw $it") }
                    finished.incrementAndGet()
                }
            },
        )
    }

    /** The stream's owner lets it go. */
    @Operation(runOnce = true)
    fun cut() {
        cutAsked = true
        linked.cut(CODE, CODE) { broken.add("no link was refused") }
    }

    @Operation(nonParallelGroup = "connection")
    fun turn() {
        if (place == StepPlace.Inside) inbox.drain(::did)
    }

    @Operation(nonParallelGroup = "connection")
    fun bytesCome() = arrives(StreamRecvStep.data(1, fin = false))

    @Operation(nonParallelGroup = "connection", runOnce = true)
    fun peerFinishes() = arrives(StreamRecvStep.data(0, fin = true))

    private fun arrives(step: StreamRecvStep) {
        if (place == StepPlace.AfterEnd) return
        pass++
        repeat(port.size) { port.poll()?.let(::push) }
        api.streamRecvSteps.addLast(step)
        table.thenSteps { table.entryOf(STREAM).wakeReader(table) }
    }

    @Operation(nonParallelGroup = "connection", runOnce = true)
    fun end() {
        place = StepPlace.AfterEnd
        table.thenSteps {
            inbox.shut(ConnEnd.Released) { it.gone(ConnEnd.Released) }
            table.endAll(ConnEnd.Released)
        }
    }

    @Operation
    fun endpointRuns() {
        endpoint.poll()?.run()
    }

    @Validate
    fun validate() {
        settle()
        if (started && cutAsked && finished.get() != 1) broken.add("a cut stream's pump goes on")
        if (place == StepPlace.Inside) end()
        settle()
        if (finished.get() != (if (started) 1 else 0)) broken.add("the pump came to its end ${finished.get()} times")
        check(broken.isEmpty()) { broken.joinToString() }
    }

    private fun settle() {
        var turns = 0
        while (port.isNotEmpty() || !inbox.looksEmpty() || endpoint.isNotEmpty()) {
            check(++turns <= MOST_TURNS) { "the link asks for turns and does nothing in them" }
            pass++
            repeat(port.size) { port.poll()?.let(::push) }
            if (place == StepPlace.Inside) inbox.drain(::did)
            while (true) endpoint.poll()?.run() ?: break
        }
    }

    @Test
    fun aLinksPumpHasOneAnswerForEachCallAndItsEndWhoeverEndsTheStream() {
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(1_000))
            .sequentialSpecification(InsideLinkSpec::class.java)
            .check(this::class)
    }

    private companion object {
        const val MOST_TURNS = 100
        val STREAM = QuicStreamId(0L)
        val CODE = QuicAppErrorCode(7L)
        val DRAINS = testLoopMemory().drains

        /** One memory for every run: a run's one pump alone uses it, and nothing reads what is in it. */
        val INTO = BufferFactory.deterministic().allocate(8.bytes)
        val ONE_BYTE: List<ReadBuffer> =
            listOf(
                BufferFactory.deterministic().allocate(1.bytes).apply {
                    writeByte(1)
                    resetForRead()
                },
            )
    }
}

/** The operations answer nothing; the audit is [InsideLinkLincheckTest.validate]. */
@Suppress("unused")
class InsideLinkSpec {
    fun link() = Unit

    fun cut() = Unit

    fun turn() = Unit

    fun bytesCome() = Unit

    fun peerFinishes() = Unit

    fun end() = Unit

    fun endpointRuns() = Unit
}
